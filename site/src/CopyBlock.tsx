import { useRef, useState } from 'react'

export function CopyBlock({ children, label = 'Copy', compact = false }: {
  children: string
  label?: string
  compact?: boolean
}) {
  const [copied, setCopied] = useState('')
  const code = useRef<HTMLElement>(null)
  async function copy() {
    try {
      await navigator.clipboard.writeText(children)
      setCopied('Copied!')
    } catch {
      const selection = window.getSelection()
      if (selection && code.current) {
        selection.selectAllChildren(code.current)
        setCopied('Selected · copy manually')
      }
    }
    window.setTimeout(() => setCopied(''), 2500)
  }
  return (
    <div className="snippet">
      <pre>
        <code ref={code}>{children}</code>
      </pre>
      <button onClick={copy} aria-live="polite">
        {compact && (!copied || copied === 'Copied!') ? (
          <svg width="18" height="18" viewBox="0 0 24 24" stroke="currentColor" strokeWidth="1.8"
            fill="none" role="img" aria-label={copied || label}>
            {copied ? (
              <path d="m4 12 5 5L20 6" />
            ) : (
              <>
                <rect x="8" y="8" width="13" height="13" rx="2" />
                <path d="M15 5V4a1 1 0 0 0-1-1H5a2 2 0 0 0-2 2v9a1 1 0 0 0 1 1h1" />
              </>
            )}
          </svg>
        ) : copied || label}
      </button>
    </div>
  )
}
