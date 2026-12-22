import { isValidElement, useEffect, useState, type ReactNode } from 'react'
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

const guideInfo: Record<string, [string, string]> = {
  '/wiki': ['Install or migrate a server', 'M12 5C8 2 4 3 2 4v15c3-1 7-1 10 1 3-2 7-2 10-1V4c-2-1-6-2-10 1Zm0 0v15'],
  '/wiki/configuration': ['Edit pillow.yml', 'M3 7h5m4 0h9M3 17h9m4 0h5M8 5h4v4H8zm4 10h4v4h-4z'],
  '/wiki/commands': ['Commands and permissions', 'm4 6 6 6-6 6m9 0h7'],
  '/wiki/tuning': ['Java settings and small hosts', 'M3 18a10 10 0 1 1 18 0H3Zm9-4 5-6M6 13h1m5-7v1'],
  '/wiki/storage': ['Compression and disk space', 'M4 4h16v6H4zm0 10h16v6H4zM7 7h1m-1 10h1'],
  '/wiki/benchmarks': ['Test setup and results', 'M4 4v16h17M9 15V9m5 6V5m5 10v-4'],
  '/wiki/developers': ['Build from source and use the API', 'm7 7-5 5 5 5M17 7l5 5-5 5M14 4l-4 16'],
}

export function WikiNav({ directory = false }: { directory?: boolean }) {
  const [query, setQuery] = useState('')
  const term = query.trim().toLowerCase()
  const matches = term && index.filter((row) => row.search.includes(term))
  return (
    <nav className={directory ? 'directory split' : 'wiki-nav'} aria-label="Wiki pages">
      <div>
        {directory && <h2>Server guides</h2>}
        <label className="wiki-search">
          <svg width="18" height="18" viewBox="0 0 24 24" stroke="currentColor" strokeWidth="2"
            fill="none" aria-hidden="true">
            <circle cx="10" cy="10" r="7" />
            <path d="m15 15 6 6" />
          </svg>
          <input
            aria-label="Search the wiki"
            type="search"
            value={query}
            placeholder="Search the wiki"
            onChange={(e) => setQuery(e.target.value)}
          />
        </label>
        {matches && (
          <small role="status">
            {matches.length ? `${matches.length} ${matches.length === 1 ? 'match' : 'matches'}` : 'No matches. Try a shorter search.'}
          </small>
        )}
      </div>
      <div className={matches ? 'search-results' : 'guide-list'}>
        {matches ? matches.map((row) => (
          <Link to={row.url} onClick={() => setQuery('')} key={row.url}>
            {row.title}
          </Link>
        )) : articles.map((page) => {
          const [description, icon] = guideInfo[page.path]
          return (
            <NavLink end key={page.path} to={page.path}>
              <svg width="19" height="19" viewBox="0 0 24 24" stroke="currentColor" strokeWidth="1.7"
                strokeLinecap="round" strokeLinejoin="round" fill="none" aria-hidden="true">
                <path d={icon} />
              </svg>
              <span>{page.label}</span>
              {directory && <small>{description}</small>}
              {directory && <span aria-hidden="true">→</span>}
            </NavLink>
          )
        })}
      </div>
    </nav>
  )
}

function useCurrentHeading(page: Article) {
  const [active, setActive] = useState('')
  useEffect(() => {
    const headings = page.sections.map(({ id }) => document.getElementById(id)!)
    function update() {
      const atEnd = window.scrollY + window.innerHeight >= document.documentElement.scrollHeight - 2
      const current = atEnd ? headings.at(-1) : headings.filter((h) => h.getBoundingClientRect().top <= 135).at(-1)
      setActive(current?.id ?? '')
    }
    update()
    window.addEventListener('scroll', update, { passive: true })
    window.addEventListener('resize', update)
    return () => {
      window.removeEventListener('scroll', update)
      window.removeEventListener('resize', update)
    }
  }, [page])
  return active
}

export function Wiki({ page }: { page: Article }) {
  const active = useCurrentHeading(page)
  const toc = (
    <nav aria-label="On this page">
      {page.sections.map(({ id, title, short }) => (
        <Link key={id} to={page.path + '#' + id} aria-current={active === id ? 'location' : undefined}>
          {short || title}
        </Link>
      ))}
    </nav>
  )
  const i = articles.indexOf(page)
  const prev = articles[i - 1],
    next = articles[i + 1]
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
            <h2 id={id}>
              {title}
              <Link className="anchor" to={page.path + '#' + id} aria-label={`Link to ${title}`}>#</Link>
            </h2>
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
