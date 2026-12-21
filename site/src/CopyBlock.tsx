import { useRef, useState } from 'react'

export function CopyBlock({ children, label = 'Copy' }: { children: string; label?: string }) {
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
        {copied || label}
      </button>
    </div>
  )
}
