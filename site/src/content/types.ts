import type { ReactNode } from 'react'

export interface Article {
  path: string
  title: string
  label: string
  description: string
  intro: ReactNode
  sections: { id: string; title: string; short?: string; body: ReactNode }[]
}
