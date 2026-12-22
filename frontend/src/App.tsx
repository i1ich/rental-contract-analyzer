import { useCallback, useEffect, useRef, useState } from 'react'
import UploadZone from './components/UploadZone'
import ResultsView from './components/ResultsView'
import AnalysisProgress from './components/AnalysisProgress'
import Disclaimer from './components/Disclaimer'
import TransferConsent from './components/TransferConsent'
import DisclaimerAcceptance from './components/DisclaimerAcceptance'
import LicenseKeyInput from './components/LicenseKeyInput'
import {
  ApiError,
  loadLicenseKey,
  loadPendingJob,
  requestUploadUrl,
  saveLicenseKey,
  savePendingJob,
  startAnalysis,
  uploadFile,
  waitForAnalysis,
} from './api'
import type { PendingJob } from './api'
import type { AnalysisResult } from './types'
import { MOCK_ANALYSIS_RESULT } from './mockData'
import './App.css'

type Stage = 'idle' | 'uploading' | 'analyzing' | 'done' | 'error'

const TITLE = 'LeaseLens — Revisá tu Contrato'

export default function App() {
  // The job this tab is waiting for or showing. It survives a reload (see api.ts), so the page can
  // open straight into the wait; the effect below does the waiting.
  const [job, setJob] = useState<PendingJob | null>(loadPendingJob)
  const [stage, setStage] = useState<Stage>(job ? 'analyzing' : 'idle')
  const [error, setError] = useState<{ message: string; canResume: boolean } | null>(null)
  const [result, setResult] = useState<AnalysisResult | null>(null)
  // Consent to the cross-border transfer — see TransferConsent for why this gate exists.
  const [transferConsent, setTransferConsent] = useState(false)
  // Acceptance of the full disclaimer / release of liability. Also per analysis and never
  // pre-checked; the API independently refuses any request that does not carry it.
  const [disclaimerAccepted, setDisclaimerAccepted] = useState(false)
  // Usage-limited access key (T18). Unlike consent it persists across analyses — it is the
  // user's credential, not a per-transfer act — so reset() leaves it alone.
  const [licenseKey, setLicenseKey] = useState(loadLicenseKey)
  const [keyRejected, setKeyRejected] = useState(false)
  const [remainingUses, setRemainingUses] = useState<number | null>(null)
  const errorHeadingRef = useRef<HTMLHeadingElement>(null)

  const waiting = stage === 'analyzing' && job !== null
  const jobId = job?.jobId

  const fail = useCallback((cause: unknown) => {
    const known = cause instanceof ApiError
    const canResume = known && cause.canResume
    // A job that can't be resumed is over; forget it so a reload doesn't bring the error back.
    if (!canResume) {
      savePendingJob(null)
      setJob(null)
    }
    setError({ message: known ? cause.message : 'Ocurrió un error inesperado. Probá de nuevo.', canResume })
    setStage('error')
  }, [])

  useEffect(() => {
    if (!waiting || jobId === undefined) return
    const controller = new AbortController()
    waitForAnalysis(jobId, controller.signal).then(
      (analysis) => {
        if (controller.signal.aborted) return
        setResult(analysis.result)
        setRemainingUses(analysis.remainingUses)
        setStage('done')
      },
      (cause: unknown) => {
        if (!controller.signal.aborted) fail(cause)
      },
    )
    return () => controller.abort()
  }, [waiting, jobId, fail])

  // People switch tabs during a two-minute wait; the title tells them when to come back.
  useEffect(() => {
    document.title =
      stage === 'done' ? `Listo · ${TITLE}` : stage === 'analyzing' ? `Analizando… · ${TITLE}` : TITLE
  }, [stage])

  useEffect(() => {
    if (stage === 'error') errorHeadingRef.current?.focus()
  }, [stage])

  function handleLicenseKeyChange(value: string) {
    setLicenseKey(value)
    saveLicenseKey(value)
  }

  function reset() {
    savePendingJob(null)
    setJob(null)
    setStage('idle')
    setError(null)
    setResult(null)
    setRemainingUses(null)
    // Cleared deliberately: consent is given per transfer, so analyzing another contract asks
    // again rather than carrying over the previous contract's answer.
    setTransferConsent(false)
    setDisclaimerAccepted(false)
  }

  async function handleFileSelected(file: File) {
    setError(null)
    try {
      setStage('uploading')
      const { uploadUrl, objectKey, requiredContentType } = await requestUploadUrl(file.size, licenseKey)
      await uploadFile(uploadUrl, requiredContentType, file)

      // Two steps rather than one: the API accepts the job and hands back an id, and the result
      // is collected by polling. See api.ts — a real analysis outlives API Gateway's 29s cap.
      const accepted = { jobId: await startAnalysis(objectKey, licenseKey), startedAt: Date.now() }
      savePendingJob(accepted)
      setJob(accepted)
      setStage('analyzing')
    } catch (cause) {
      fail(cause)
    }
  }

  const missing: string[] = []
  if (licenseKey.trim() === '') missing.push('Ingresar tu clave de acceso')
  else if (keyRejected) missing.push('Usar una clave de acceso vigente')
  if (!disclaimerAccepted) missing.push('Aceptar el aviso legal')
  if (!transferConsent) missing.push('Aceptar el envío a Estados Unidos')

  return (
    <main className="app">
      <header className="app__header">
        <h1>LeaseLens</h1>
        <p>Revisá tu contrato de alquiler antes de firmarlo.</p>
      </header>

      {stage === 'idle' && (
        <>
          <LicenseKeyInput
            value={licenseKey}
            onChange={handleLicenseKeyChange}
            onRejectedChange={setKeyRejected}
          />
          <DisclaimerAcceptance checked={disclaimerAccepted} onChange={setDisclaimerAccepted} />
          <TransferConsent checked={transferConsent} onChange={setTransferConsent} />
          <UploadZone onFileSelected={handleFileSelected} missing={missing} />
          {import.meta.env.DEV && (
            <button type="button" className="button button--dev" onClick={() => { setResult(MOCK_ANALYSIS_RESULT); setStage('done') }}>
              Ver datos de ejemplo (solo dev)
            </button>
          )}
          <Disclaimer />
        </>
      )}

      {(stage === 'uploading' || stage === 'analyzing') && (
        <AnalysisProgress stage={stage} startedAt={stage === 'analyzing' && job ? job.startedAt : null} />
      )}

      {stage === 'error' && error && (
        <section className="failure">
          <h2 ref={errorHeadingRef} tabIndex={-1}>
            {error.canResume ? 'Se cortó la espera' : 'No pudimos completar el análisis'}
          </h2>
          <p role="alert">{error.message}</p>
          {error.canResume && (
            <button type="button" className="button" onClick={() => setStage('analyzing')}>
              Seguir esperando
            </button>
          )}
          <button type="button" className={error.canResume ? 'button button--secondary' : 'button'} onClick={reset}>
            {error.canResume ? 'Empezar de nuevo' : 'Intentar de nuevo'}
          </button>
        </section>
      )}

      {stage === 'done' && result && <ResultsView result={result} onAnalyzeAnother={reset} remainingUses={remainingUses} />}
    </main>
  )
}
