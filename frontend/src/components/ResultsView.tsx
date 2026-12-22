import { useEffect, useRef, useState } from 'react'
import type { AnalysisResult, Severity } from '../types'
import FindingCard from './FindingCard'
import Disclaimer from './Disclaimer'

interface ResultsViewProps {
  result: AnalysisResult
  onAnalyzeAnother: () => void
  /** License balance after this analysis; null/undefined when unknown (e.g. sample data). */
  remainingUses?: number | null
}

type Filter = 'all' | Severity

const SEVERITY_ORDER: Severity[] = ['red', 'yellow', 'green']
const FILTER_LABEL: Record<Filter, string> = {
  all: 'Todas',
  red: 'Alertas',
  yellow: 'A revisar',
  green: 'Favorables',
}

export default function ResultsView({ result, onAnalyzeAnother, remainingUses }: ResultsViewProps) {
  const [filter, setFilter] = useState<Filter>('all')
  const headingRef = useRef<HTMLHeadingElement>(null)

  // The view replaced the one the user was on: move focus (and the screen reader) to its start.
  useEffect(() => headingRef.current?.focus(), [])

  // The prompt asks for this order but a model may not keep it. Stable, so ties keep the model's.
  const findings = [...result.findings].sort(
    (a, b) => SEVERITY_ORDER.indexOf(a.severity) - SEVERITY_ORDER.indexOf(b.severity),
  )
  const count = (severity: Severity) => findings.filter((finding) => finding.severity === severity).length
  const filters: Filter[] = ['all', ...SEVERITY_ORDER.filter((severity) => count(severity) > 0)]
  const visible = filter === 'all' ? findings : findings.filter((finding) => finding.severity === filter)

  return (
    <div className="results-view">
      <section className="results-view__summary">
        <h2 ref={headingRef} tabIndex={-1}>
          Resumen
        </h2>
        <p>{result.summary}</p>
        {result.truncated && (
          <p className="notice">
            <strong>Analizamos solo una parte.</strong> El documento es muy largo y el final quedó sin
            revisar: leelo con atención.
          </p>
        )}
        {result.cachedAt && (
          <p className="results-view__cached-note">
            Este contrato ya había sido analizado antes — resultado servido desde caché.
          </p>
        )}
      </section>

      {findings.length > 0 ? (
        <>
          {/* With a single severity there is nothing to filter. */}
          {filters.length > 2 && (
            <div className="filter" role="group" aria-label="Filtrar cláusulas por importancia">
              {filters.map((option) => (
                <button
                  key={option}
                  type="button"
                  className="filter__option"
                  aria-pressed={filter === option}
                  onClick={() => setFilter(option)}
                >
                  {option !== 'all' && <span className={`severity-dot severity-dot--${option}`} aria-hidden="true" />}
                  {FILTER_LABEL[option]}
                  <span className="filter__count">{option === 'all' ? findings.length : count(option)}</span>
                </button>
              ))}
            </div>
          )}
          {/* Remounted per filter so the entrance plays for the new set, not for reused rows. */}
          <ul className="results-view__findings" key={filter}>
            {visible.map((finding, index) => (
              <FindingCard key={index} finding={finding} index={index} />
            ))}
          </ul>
        </>
      ) : (
        <p className="results-view__no-findings">No se encontraron cláusulas para destacar.</p>
      )}

      <Disclaimer />

      {remainingUses != null && (
        <p className="results-view__remaining">
          {remainingUses === 0
            ? 'Usaste todos los análisis de tu clave de acceso.'
            : remainingUses === 1
              ? 'Te queda 1 análisis con tu clave de acceso.'
              : `Te quedan ${remainingUses} análisis con tu clave de acceso.`}
        </p>
      )}

      <button type="button" className="button button--secondary" onClick={onAnalyzeAnother}>
        Analizar otro contrato
      </button>
    </div>
  )
}
