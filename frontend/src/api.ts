import type { AnalysisResult } from './types'
import disclaimer from './legal/disclaimer.json'

// Version of the disclaimer text shown to the user; the API only accepts the current one.
const DISCLAIMER_VERSION: string = disclaimer.version

// Set at build/dev time (e.g. .env.local: VITE_API_BASE_URL=https://<api-id>.execute-api.sa-east-1.amazonaws.com/prod)
// once the API is deployed (T9/T16). Empty string keeps requests same-origin, which will 404
// against the Vite dev server until it's configured — see the README dev instructions.
const API_BASE_URL = import.meta.env.VITE_API_BASE_URL ?? ''

// Mirrors GenerateUploadUrlHandler.MAX_UPLOAD_SIZE_BYTES (functions/generate-upload-url) — kept
// in sync manually since the two can't share a constant across the JS/Java boundary.
export const MAX_UPLOAD_SIZE_BYTES = 10 * 1024 * 1024

export class ApiError extends Error {
  /** HTTP status of the answer; undefined when there was none. */
  readonly status?: number
  /** The analysis may still be running: waiting again for the same job can succeed. */
  readonly canResume: boolean

  constructor(message: string, options: { status?: number; canResume?: boolean } = {}) {
    super(message)
    this.status = options.status
    this.canResume = options.canResume ?? false
  }
}

const OFFLINE_MESSAGE = 'No pudimos conectarnos. Revisá tu conexión y probá de nuevo.'

/** fetch() that reports an unreachable server as an ApiError instead of a raw TypeError. */
async function request(url: string, init?: RequestInit): Promise<Response> {
  try {
    return await fetch(url, init)
  } catch {
    throw new ApiError(OFFLINE_MESSAGE)
  }
}

interface UploadUrlResponse {
  uploadUrl: string
  objectKey: string
  requiredContentType: string
  expiresInSeconds: number
}

// The API refuses to issue an upload URL without a license key, the accepted disclaimer and the
// transfer consent, exactly like /analyze: the UI gate is a convenience, this is the enforcement.
// Callers only get here after the user ticked both boxes (see App).
export async function requestUploadUrl(fileSizeBytes: number, licenseKey: string): Promise<UploadUrlResponse> {
  const res = await request(`${API_BASE_URL}/upload-url`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      fileSizeBytes,
      licenseKey: licenseKey.trim(),
      disclaimerAccepted: true,
      disclaimerVersion: DISCLAIMER_VERSION,
      transferConsent: true,
    }),
  })
  if (!res.ok) {
    throw new ApiError((await safeErrorMessage(res)) ?? 'No pudimos preparar la subida del archivo.')
  }
  return res.json() as Promise<UploadUrlResponse>
}

export async function uploadFile(uploadUrl: string, requiredContentType: string, file: File): Promise<void> {
  const res = await request(uploadUrl, {
    method: 'PUT',
    headers: { 'Content-Type': requiredContentType },
    body: file,
  })
  if (!res.ok) {
    throw new ApiError('No pudimos subir el archivo. Probá de nuevo.')
  }
}

// Analysis is asynchronous: POST /analyze only accepts the job and answers immediately with a
// jobId, and the result is collected by polling GET /analyze/{jobId}. That is not a stylistic
// choice — API Gateway caps a REST integration at a hard, unconfigurable 29s while a real analysis
// takes ~83-92s, so the synchronous version of this call returned 504 on every cache miss.

// Poll spacing: fast enough that a cache hit (which the worker resolves in well under a second)
// still feels instant, slow enough that a full ~90s analysis costs ~45 requests rather than
// hundreds — and API Gateway is throttled at 5 req/s across all users (T13).
const POLL_INTERVAL_MS = 2000

// Ceiling on how long we wait before giving up. The API itself declares a job dead 330s after it
// started (AnalysisJobStore.STALE_AFTER_SECONDS), so this only has to be longer than that.
const POLL_TIMEOUT_MS = 7 * 60 * 1000

// About 15 seconds without a usable answer. A phone that switches networks needs more than a blip.
const MAX_CONSECUTIVE_FAILURES = 8

interface StartAnalysisResponse {
  jobId: string
  status: string
}

type AnalysisJobStatus =
  | { status: 'pending' }
  // remainingUses is the license balance after this analysis was charged (T18).
  | { status: 'done'; result: AnalysisResult; remainingUses?: number }
  | { status: 'error'; error: string; errorStatusCode: number }

export interface AnalysisOutcome {
  result: AnalysisResult
  remainingUses: number | null
}

// The license key lives in localStorage rather than the URL, so it never shows up in browser
// history, server logs or referrers. Storage can be blocked (private windows, site-data settings),
// in which case the key simply has to be typed again.
const LICENSE_KEY_STORAGE = 'leaselens.licenseKey'

export function loadLicenseKey(): string {
  try {
    return localStorage.getItem(LICENSE_KEY_STORAGE) ?? ''
  } catch {
    return ''
  }
}

export function saveLicenseKey(key: string): void {
  try {
    localStorage.setItem(LICENSE_KEY_STORAGE, key)
  } catch {
    // Not persisting is fine; the in-memory value still works for this session.
  }
}

export type LicenseState = 'active' | 'exhausted' | 'expired' | 'revoked'

export interface LicenseStatus {
  state: LicenseState
  usable: boolean
  totalUses: number
  remainingUses: number
  // ISO instant; null for old keys issued before monthly expiry existed.
  expiresAt: string | null
}

/** Read-only look at a key: how many uses are left and when it expires. Charges nothing. */
export async function fetchLicenseStatus(licenseKey: string): Promise<LicenseStatus> {
  const res = await request(`${API_BASE_URL}/license-status`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ licenseKey: licenseKey.trim() }),
  })
  if (!res.ok) {
    throw new ApiError((await safeErrorMessage(res)) ?? 'No pudimos verificar la clave.', { status: res.status })
  }
  return res.json() as Promise<LicenseStatus>
}

/** The analysis this tab is waiting for or showing. */
export interface PendingJob {
  jobId: string
  startedAt: number
}

// Lets a reload pick the analysis up again instead of throwing away one that was already paid for.
// sessionStorage, not localStorage: the job id is all it takes to read the result, so it should not
// outlive the tab.
const JOB_STORAGE = 'leaselens.job'

export function loadPendingJob(): PendingJob | null {
  try {
    const job = JSON.parse(sessionStorage.getItem(JOB_STORAGE) ?? 'null') as Partial<PendingJob> | null
    return typeof job?.jobId === 'string' && typeof job.startedAt === 'number'
      ? { jobId: job.jobId, startedAt: job.startedAt }
      : null
  } catch {
    return null
  }
}

export function savePendingJob(job: PendingJob | null): void {
  try {
    if (job) sessionStorage.setItem(JOB_STORAGE, JSON.stringify(job))
    else sessionStorage.removeItem(JOB_STORAGE)
  } catch {
    // Without storage a reload starts over, as it always did.
  }
}

export async function startAnalysis(objectKey: string, licenseKey: string): Promise<string> {
  const res = await request(`${API_BASE_URL}/analyze`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    // The API refuses without these on every request; the caller only reaches this point after the
    // user ticked both checkboxes (see DisclaimerAcceptance, TransferConsent and App).
    body: JSON.stringify({
      objectKey,
      licenseKey: licenseKey.trim(),
      disclaimerAccepted: true,
      disclaimerVersion: DISCLAIMER_VERSION,
      transferConsent: true,
    }),
  })
  if (!res.ok) {
    throw new ApiError((await safeErrorMessage(res)) ?? 'No pudimos analizar el contrato.')
  }
  const body = (await res.json()) as StartAnalysisResponse
  if (!body.jobId) {
    throw new ApiError('No pudimos analizar el contrato.')
  }
  return body.jobId
}

/**
 * Polls until the analysis finishes, fails, or we give up waiting.
 *
 * A transient network blip during a two-minute poll shouldn't destroy an analysis that is still
 * running and already paid for, so failed polls are tolerated and retried; only a run of
 * consecutive failures is treated as fatal, and even then the caller may wait for the job again.
 *
 * Aborting `signal` stops the polling; the promise then rejects with the signal's reason.
 */
export async function waitForAnalysis(jobId: string, signal: AbortSignal): Promise<AnalysisOutcome> {
  const deadline = Date.now() + POLL_TIMEOUT_MS
  let consecutiveFailures = 0

  for (let first = true; Date.now() < deadline; first = false) {
    if (!first) await sleep(POLL_INTERVAL_MS)
    signal.throwIfAborted()

    let res: Response
    try {
      res = await fetch(`${API_BASE_URL}/analyze/${encodeURIComponent(jobId)}`, { signal })
    } catch {
      signal.throwIfAborted()
      if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
        throw new ApiError('Perdimos la conexión, pero tu análisis puede seguir en curso.', { canResume: true })
      }
      continue
    }

    if (res.status === 404) {
      throw new ApiError(
        (await safeErrorMessage(res)) ?? 'No encontramos este análisis. Probá subir el contrato de nuevo.',
      )
    }
    if (!res.ok) {
      if (++consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
        throw new ApiError('No pudimos consultar el estado de tu análisis, pero puede seguir en curso.', {
          canResume: true,
        })
      }
      continue
    }

    consecutiveFailures = 0
    const job = (await res.json()) as AnalysisJobStatus
    if (job.status === 'done') {
      return { result: job.result, remainingUses: job.remainingUses ?? null }
    }
    if (job.status === 'error') {
      throw new ApiError(job.error || 'No pudimos analizar el contrato.')
    }
    // status === 'pending' — keep waiting.
  }

  throw new ApiError('El análisis está tardando más de lo esperado.', { canResume: true })
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms))
}

async function safeErrorMessage(res: Response): Promise<string | null> {
  try {
    const body: unknown = await res.json()
    if (body && typeof body === 'object' && 'error' in body && typeof body.error === 'string') {
      return body.error
    }
    return null
  } catch {
    return null
  }
}
