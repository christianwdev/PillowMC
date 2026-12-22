import { useEffect, useRef } from 'react'
import { Link, NavLink, Route, Routes, useLocation } from 'react-router'
import { articles, asset, domain, home, pages } from './content'
import { Home } from './Home'
import { Wiki, WikiNav } from './Wiki'

function toggleTheme() {
  const root = document.documentElement
  const theme = getComputedStyle(root).colorScheme === 'dark' ? 'light' : 'dark'
  root.dataset.theme = theme
  try {
    localStorage.setItem('pillow-theme', theme)
  } catch {
    /* Session only */
  }
}

const project = 'https://github.com/christianwdev/PillowMC'
const brand = (
  <Link className="brand" to="/">
    <img width="34" height="34" alt="" src={asset('pillow.svg')} />
    <span>Pillow<span className="brand-mc">MC</span></span>
  </Link>
)
const nav = (
  <>
    <Link to="/#why">Why PillowMC</Link>
    <Link to="/#downloads">Downloads</Link>
    <Link to="/#benchmarks">Benchmarks</Link>
    <Link to="/#estimate">Estimator</Link>
    <NavLink to="/wiki">Wiki</NavLink>
  </>
)

const github = (
  <a className="github" href={project}>
    <svg width="19" height="19" fill="currentColor" viewBox="0 0 24 24" aria-hidden="true">
      <path d="M12 .5a12 12 0 0 0-3.79 23.39c.6.11.82-.26.82-.58v-2.24c-3.34.73-4.04-1.42-4.04-1.42-.55-1.39-1.34-1.76-1.34-1.76-1.09-.75.08-.73.08-.73 1.21.09 1.84 1.25 1.84 1.25 1.07 1.83 2.81 1.3 3.5.99.11-.78.42-1.3.76-1.6-2.67-.3-5.47-1.34-5.47-5.94 0-1.31.47-2.38 1.24-3.22-.12-.3-.54-1.53.12-3.18 0 0 1.01-.32 3.3 1.23a11.49 11.49 0 0 1 6 0c2.29-1.55 3.3-1.23 3.3-1.23.66 1.65.24 2.88.12 3.18.77.84 1.24 1.91 1.24 3.22 0 4.62-2.81 5.63-5.49 5.93.43.37.82 1.11.82 2.24v3.28c0 .32.22.7.83.58A12 12 0 0 0 12 .5Z" />
    </svg>
    GitHub
    <svg width="14" height="14" viewBox="0 0 14 14" fill="none" stroke="currentColor" strokeWidth="1.6" aria-hidden="true">
      <path d="M3 11 11 3M3 3h8v8" />
    </svg>
  </a>
)

export function App() {
  const location = useLocation()
  const path = location.pathname.replace(/\/$/, '') || '/'
  const drawer = useRef<HTMLDialogElement>(null)
  const trigger = useRef<HTMLButtonElement>(null)
  const wiki = path.startsWith('/wiki')
  useEffect(() => {
    const page = pages.find((p) => p.path === path) ?? home
    document.title = page === home ? page.title : page.title + ' · PillowMC Wiki'
    document.querySelector('link[rel=canonical]')?.setAttribute('href', domain + path)
    for (const name of [
      'description',
      'og:description',
      'twitter:description',
      'og:title',
      'twitter:title',
      'og:url',
    ]) {
      document
        .querySelector('meta[name="' + name + '"],meta[property="' + name + '"]')
        ?.setAttribute(
          'content',
          name.endsWith('description')
            ? page.description
            : name.endsWith('title')
              ? document.title
              : domain + path,
        )
    }
    const section = document.getElementById(location.hash.slice(1))
    if (section) section.scrollIntoView()
    else window.scrollTo(0, 0)
  }, [location, path])
  return (
    <>
      <a className="skip" href="#main">
        Skip to content
      </a>
      <header>
        <div className="wrap row">
          {brand}
          <nav aria-label="Main">{nav}</nav>
          {github}
          <button className="theme" onClick={toggleTheme} aria-label="Toggle theme">
            <svg
              width="22"
              height="22"
              viewBox="0 0 24 24"
              stroke="currentColor"
              strokeWidth="1.8"
              fill="none"
              aria-hidden="true"
            >
              <path className="moon" d="M21 13A9 9 0 1 1 11 3a7 7 0 0 0 10 10Z" />
              <g className="sun">
                <circle cx="12" cy="12" r="4" />
                <path d="M12 1v3m0 16v3M1 12h3m16 0h3M4 4l2 2m12 12 2 2M4 20l2-2M18 6l2-2" />
              </g>
            </svg>
          </button>
          <button
            ref={trigger}
            className="menu"
            aria-haspopup="dialog"
            onClick={() => drawer.current?.showModal()}
          >
            Menu
          </button>
        </div>
      </header>
      <dialog
        ref={drawer}
        aria-label="Navigation"
        onClose={() => trigger.current?.focus()}
        onClick={(e) => {
          if ((e.target as Element).closest('a') || e.target === drawer.current) drawer.current?.close()
        }}
      >
        <div>
          <button onClick={() => drawer.current?.close()}>Close ×</button>
          {wiki && <WikiNav key={path} />}
          <nav aria-label="Site">{nav}{github}</nav>
        </div>
      </dialog>
      <main id="main">
        <Routes>
          <Route path="/" element={<Home />} />
          {articles.map((page) => (
            <Route key={page.path} path={page.path} element={<Wiki page={page} />} />
          ))}
          <Route
            path="*"
            element={
              <div className="wrap section">
                <h1>Page not found</h1>
                <Link to="/">Return home</Link>
              </div>
            }
          />
        </Routes>
      </main>
      <footer>
        <div className="wrap row">
          {brand}
          <span>Open source · MIT License</span>
          <Link to="/#wiki-hub">Server guides</Link>
          <a href={project}>GitHub ↗</a>
        </div>
      </footer>
    </>
  )
}
