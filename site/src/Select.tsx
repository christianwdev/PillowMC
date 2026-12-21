import type { ComponentProps } from 'react'

export function Select(props: ComponentProps<'select'>) {
  return (
    <span className="select">
      <select {...props} />
      <svg width="18" height="18" viewBox="0 0 18 18" aria-hidden="true">
        <path
          d="m4 7 5 5 5-5"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.8"
          strokeLinecap="round"
          strokeLinejoin="round"
        />
      </svg>
    </span>
  )
}
