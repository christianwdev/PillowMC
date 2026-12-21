import { renderToString, renderToStaticMarkup } from 'react-dom/server'
import { StaticRouter } from 'react-router'
import { App } from './App'
import { domain, pages } from './content'

export const routes = pages.map((page) => page.path)

export function render(path: string) {
  const page = pages.find((page) => page.path === path)!
  const title = path === '/' ? page.title : page.title + ' · PillowMC Wiki'
  const head = renderToStaticMarkup(
    <>
      <title>{title}</title>
      <meta name="description" content={page.description} />
      <link rel="canonical" href={domain + path} />
      <meta property="og:type" content="website" />
      <meta property="og:site_name" content="PillowMC" />
      <meta property="og:title" content={title} />
      <meta property="og:description" content={page.description} />
      <meta property="og:url" content={domain + path} />
      <meta property="og:image" content={domain + '/terrain.svg'} />
      <meta name="twitter:card" content="summary_large_image" />
      <meta name="twitter:title" content={title} />
      <meta name="twitter:description" content={page.description} />
      <meta name="twitter:image" content={domain + '/terrain.svg'} />
    </>,
  )
  const html = renderToString(
    <StaticRouter basename={import.meta.env.BASE_URL} location={import.meta.env.BASE_URL + path.slice(1)}>
      <App />
    </StaticRouter>,
  )
  return { head, html }
}
