import { useEffect, useRef, useState } from 'react'

interface AnalysisProgressProps {
  stage: 'uploading' | 'analyzing'
  /** When the analysis was accepted (ms epoch); null while uploading. */
  startedAt: number | null
}

const STEPS = [
  { stage: 'uploading', label: 'Subir el archivo' },
  { stage: 'analyzing', label: 'Leer y analizar las cláusulas' },
] as const

// What the prompt's checklist covers (LlmAnalysisService). Shown as information, not as progress:
// the model does all of it in one call, so ticking these off one by one would be made up.
const CHECKS = [
  'Salida anticipada y multas',
  'Reparaciones y mantenimiento',
  'Garantía y pagos extra',
  'Renovación y prórroga',
  'Atrasos e intereses',
  'Acceso del propietario',
]

const USUAL_SECONDS = 120

/**
 * The wait. A real analysis takes a minute or two, so this says what is done, what is happening
 * and for how long. Saying "unos segundos" (as it did while the call was synchronous) trains people
 * to think it's stuck and reload.
 */
export default function AnalysisProgress({ stage, startedAt }: AnalysisProgressProps) {
  const headingRef = useRef<HTMLHeadingElement>(null)
  const seconds = useElapsedSeconds(startedAt)
  const current = STEPS.findIndex((step) => step.stage === stage)

  useEffect(() => headingRef.current?.focus(), [])

  return (
    <section className="progress">
      <h2 className="progress__title" ref={headingRef} tabIndex={-1}>
        Estamos revisando tu contrato
      </h2>

      {/* Only the stage is announced. The timer changes every second and would never stop talking. */}
      <p className="visually-hidden" role="status">
        {stage === 'uploading' ? 'Subiendo tu contrato' : 'Analizando tu contrato'}
      </p>

      <ol className="steps">
        {STEPS.map((step, index) => {
          const state = index < current ? 'done' : index === current ? 'active' : 'todo'
          return (
            <li key={step.stage} className={`steps__item steps__item--${state}`} aria-current={state === 'active' ? 'step' : undefined}>
              <span className="steps__mark" aria-hidden="true">
                {state === 'done' && <CheckIcon />}
              </span>
              <span>
                {step.label}
                {state === 'done' && <span className="visually-hidden"> (listo)</span>}
              </span>
              {step.stage === 'analyzing' && startedAt !== null && (
                <span className="steps__time" aria-hidden="true">
                  {formatElapsed(seconds)}
                </span>
              )}
            </li>
          )
        })}
      </ol>

      <p className="progress__hint">
        {seconds <= USUAL_SECONDS
          ? 'Suele tardar entre uno y dos minutos.'
          : 'Está tardando más de lo habitual, pero sigue en curso.'}{' '}
        {stage === 'uploading'
          ? 'No cierres esta página mientras se sube.'
          : 'Si recargás esta página, el análisis sigue donde estaba.'}
      </p>

      <div className="progress__checks">
        <p>Qué buscamos en el contrato</p>
        <ul>
          {CHECKS.map((check) => (
            <li key={check}>{check}</li>
          ))}
        </ul>
      </div>
    </section>
  )
}

function useElapsedSeconds(startedAt: number | null): number {
  const [now, setNow] = useState(() => Date.now())
  useEffect(() => {
    if (startedAt === null) return
    setNow(Date.now())
    const timer = setInterval(() => setNow(Date.now()), 1000)
    return () => clearInterval(timer)
  }, [startedAt])
  return startedAt === null ? 0 : Math.max(0, Math.floor((now - startedAt) / 1000))
}

function formatElapsed(seconds: number): string {
  return `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`
}

function CheckIcon() {
  return (
    <svg viewBox="0 0 16 16" width="12" height="12" fill="none" stroke="currentColor" strokeWidth="2.5" strokeLinecap="round" strokeLinejoin="round">
      <path d="M3 8.5 6.5 12 13 4.5" />
    </svg>
  )
}
