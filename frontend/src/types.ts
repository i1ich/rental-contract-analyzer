// Mirrors the backend's AnalysisResult/Finding shape (functions/analyze-contract/src/main/java/com/leaselens/model).
export type Severity = 'red' | 'yellow' | 'green'

export interface Finding {
  severity: Severity
  clauseQuote: string
  location: string
  plainExplanation: string
  whyItMatters: string
  quoteUnverified?: boolean
}

export interface AnalysisResult {
  summary: string
  findings: Finding[]
  cachedAt: string | null
  /** The document was too long and only its beginning was analyzed. Absent on older cached results. */
  truncated?: boolean
}
