import { isValidElement, useState, type ReactNode } from 'react'
import { Link, NavLink } from 'react-router'
import { articles } from './content'
import type { Article } from './content/types'

function text(node: ReactNode): string {
  if (Array.isArray(node)) return node.map(text).join(' ')
  if (isValidElement<{ children?: ReactNode }>(node)) return text(node.props.children)
  return typeof node === 'string' || typeof node === 'number' ? String(node) : ''
}

const index = articles.flatMap((page) =>
  [
    { url: page.path, title: page.title, body: text(page.intro) },
    ...page.sections.map((section) => ({
      url: page.path + '#' + section.id,
      title: page.label + ' · ' + section.title,
      body: text(section.body),
    })),
  ].map((entry) => ({
    ...entry,
    search: (entry.title + ' ' + entry.body).toLowerCase().replace(/\s+/g, ' '),
  })),
)

export function WikiNav() {
  const [query, setQuery] = useState('')
  const term = query.trim().toLowerCase()
  const matches = term && index.filter((row) => row.search.includes(term))
  return (
    <nav className="wiki-nav" aria-label="Wiki pages">
      <label>
        Search the wiki
        <input
          type="search"
          value={query}
          placeholder="Settings, commands…"
          onChange={(e) => setQuery(e.target.value)}
        />
      </label>
      {matches ? (
        <>
          <small role="status">
            {matches.length ? matches.length + ' matches' : 'No matches. Try a shorter search.'}
          </small>
          {matches.map((row) => (
            <Link to={row.url} onClick={() => setQuery('')} key={row.url}>
              {row.title}
            </Link>
          ))}
        </>
      ) : (
        articles.map((page) => (
          <NavLink end key={page.path} to={page.path}>
            {page.label}
          </NavLink>
        ))
      )}
    </nav>
  )
}

export function Wiki({ page }: { page: Article }) {
  const i = articles.indexOf(page)
  const prev = articles[i - 1],
    next = articles[i + 1]
  const toc = (
    <nav aria-label="On this page">
      {page.sections.map(({ id, title, short }) => (
        <Link key={id} to={page.path + '#' + id}>
          {short || title}
        </Link>
      ))}
    </nav>
  )
  return (
    <div className="docs wrap">
      <aside>
        <WikiNav />
      </aside>
      <article>
        <Link className="eyebrow" to="/wiki">
          PillowMC Wiki
        </Link>
        <h1>{page.title}</h1>
        {page.intro}
        <details className="mobile-toc" key={page.path}>
          <summary>On this page</summary>
          {toc}
        </details>
        {page.sections.map(({ id, title, body }) => (
          <section key={id}>
            <h2 id={id}>{title}</h2>
            {body}
          </section>
        ))}
        <div className="row pager">
          <Link to={prev?.path ?? '/'}>← {prev?.label ?? 'Home'}</Link>
          <Link to={next?.path ?? '/wiki'}>{next?.label ?? 'Getting started'} →</Link>
        </div>
      </article>
      <aside className="toc">
        <b>On this page</b>
        {toc}
      </aside>
    </div>
  )
}
