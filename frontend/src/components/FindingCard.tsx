import type { Finding } from '../types'

const SEVERITY_LABEL: Record<Finding['severity'], string> = {
  red: 'Alerta',
  yellow: 'A revisar',
  green: 'Favorable',
}

export default function FindingCard({ finding, index }: { finding: Finding; index: number }) {
  const hasQuote = finding.clauseQuote.trim().length > 0

  return (
    // The entrance is staggered over the first few cards only, so a long list isn't kept waiting.
    <li
      className={`finding-card finding-card--${finding.severity}`}
      style={{ animationDelay: `${Math.min(index, 5) * 50}ms` }}
    >
      <div className="finding-card__header">
        <span className={`severity-dot severity-dot--${finding.severity}`} aria-hidden="true" />
        <span className="finding-card__severity-label">{SEVERITY_LABEL[finding.severity]}</span>
        <span className="finding-card__location">{finding.location}</span>
      </div>

      {hasQuote ? (
        <blockquote className="finding-card__quote">&ldquo;{finding.clauseQuote}&rdquo;</blockquote>
      ) : (
        <p className="finding-card__quote finding-card__quote--absent">
          {finding.quoteUnverified
            ? 'No pudimos ubicar la cita textual en el contrato: verificá este punto en el documento'
            : 'Cláusula ausente en el contrato'}
        </p>
      )}

      <p className="finding-card__explanation">{finding.plainExplanation}</p>
      <p className="finding-card__why">{finding.whyItMatters}</p>
    </li>
  )
}
