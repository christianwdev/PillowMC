import { useEffect, useRef } from 'react'
import { Link, Route, Routes, useLocation } from 'react-router'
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
    <img width="34" height="34" alt="" src={asset('pillow.svg')} /> PillowMC
  </Link>
)
const nav = (
  <>
    <Link to="/#why">Why PillowMC</Link>
    <Link to="/#downloads">Downloads</Link>
    <Link to="/#benchmarks">Benchmarks</Link>
    <Link to="/#estimate">Estimator</Link>
    <Link to="/wiki">Wiki</Link>
    <a href={project}>GitHub ↗</a>
  </>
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
          <nav aria-label="Site">{nav}</nav>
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
