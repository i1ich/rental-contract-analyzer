import { useRef, useState, type DragEvent } from 'react'
import { MAX_UPLOAD_SIZE_BYTES } from '../api'

interface UploadZoneProps {
  onFileSelected: (file: File) => void
  /** What the user still has to do before a file can be chosen; empty means ready. */
  missing: string[]
}

const MAX_SIZE_LABEL = `${Math.round(MAX_UPLOAD_SIZE_BYTES / (1024 * 1024))} MB`

/** Some systems report no MIME type for a PDF; the server checks the content either way. */
function looksLikePdf(file: File): boolean {
  return file.type === 'application/pdf' || (file.type === '' && /\.pdf$/i.test(file.name))
}

export default function UploadZone({ onFileSelected, missing }: UploadZoneProps) {
  const [isDragOver, setIsDragOver] = useState(false)
  const [validationError, setValidationError] = useState<string | null>(null)
  // Someone tried to use the zone too early. Without a reaction a blocked click reads as a broken
  // page rather than as a missing step.
  const [nudged, setNudged] = useState(false)
  const inputRef = useRef<HTMLInputElement>(null)
  const disabled = missing.length > 0

  function openFilePicker() {
    if (disabled) setNudged(true)
    else inputRef.current?.click()
  }

  function validateAndSelect(file: File | undefined) {
    if (!file) return
    if (!looksLikePdf(file)) {
      setValidationError('El archivo debe ser un PDF.')
      return
    }
    if (file.size === 0) {
      setValidationError('El archivo está vacío.')
      return
    }
    if (file.size > MAX_UPLOAD_SIZE_BYTES) {
      setValidationError(`El archivo supera el tamaño máximo permitido (${MAX_SIZE_LABEL}).`)
      return
    }
    setValidationError(null)
    onFileSelected(file)
  }

  function handleDrop(event: DragEvent<HTMLDivElement>) {
    event.preventDefault()
    setIsDragOver(false)
    if (disabled) setNudged(true)
    else validateAndSelect(event.dataTransfer.files[0])
  }

  return (
    <div className="upload-zone-wrapper">
      <div
        className={`upload-zone${isDragOver ? ' upload-zone--drag-over' : ''}${disabled ? ' upload-zone--disabled' : ''}`}
        onDragOver={(event) => {
          event.preventDefault()
          if (!disabled) setIsDragOver(true)
        }}
        onDragLeave={() => setIsDragOver(false)}
        onDrop={handleDrop}
        onClick={openFilePicker}
        role="button"
        // Stays focusable even when disabled: a keyboard user needs to be able to reach it and be
        // told what's missing, which a tabIndex of -1 would prevent.
        tabIndex={0}
        aria-disabled={disabled}
        aria-describedby={disabled ? 'upload-missing' : undefined}
        onKeyDown={(event) => {
          if (event.key === 'Enter' || event.key === ' ') {
            event.preventDefault()
            openFilePicker()
          }
        }}
      >
        <DocumentIcon />
        <p className="upload-zone__title">{isDragOver ? 'Soltalo acá' : 'Elegí tu contrato en PDF'}</p>
        <p className="upload-zone__subtitle">o arrastralo hasta acá (máx. {MAX_SIZE_LABEL})</p>
        <input
          ref={inputRef}
          type="file"
          accept="application/pdf,.pdf"
          className="upload-zone__input"
          disabled={disabled}
          // The programmatic click on this input bubbles to the zone, which would open it again.
          onClick={(event) => event.stopPropagation()}
          onChange={(event) => {
            const file = event.target.files?.[0]
            // Otherwise picking the same file again after fixing it fires no event.
            event.target.value = ''
            validateAndSelect(file)
          }}
        />
      </div>
      {disabled && (
        <div className={`missing${nudged ? ' missing--nudged' : ''}`} id="upload-missing" role={nudged ? 'alert' : undefined}>
          <p>Antes de subirlo te falta:</p>
          <ul>
            {missing.map((step) => (
              <li key={step}>{step}</li>
            ))}
          </ul>
        </div>
      )}
      {!disabled && validationError && (
        <p className="field-error" role="alert">
          {validationError}
        </p>
      )}
    </div>
  )
}

function DocumentIcon() {
  return (
    <svg className="upload-zone__icon" viewBox="0 0 32 32" width="32" height="32" fill="none" stroke="currentColor" strokeWidth="1.75" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <path d="M18 4H9a2 2 0 0 0-2 2v20a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2V11z" />
      <path d="M18 4v7h7M16 24v-8M12.5 19 16 15.5 19.5 19" />
    </svg>
  )
}
