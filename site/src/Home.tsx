import { Link } from 'react-router'
import { articles, asset } from './content'
import { Benchmarks, Estimator } from './Benchmarks'
import { Downloads } from './Downloads'
import { BenchmarkConsole } from './BenchmarkConsole'
import { CopyBlock } from './CopyBlock'
import data from './data/benchmarks.json'
import { launchCommand } from './tools.mjs'

const latest = data.versions[0].minecraft
const quickStart = launchCommand({
  platform: 'unix',
  heap: '4G',
  profile: 'auto',
  jar: `pillowmc-${latest}.jar`,
})

const features = [
  [
    'block',
    'Explore sooner',
    'New terrain loads faster as you travel, so you spend less time waiting for the world to catch up.',
  ],
  [
    'memory',
    'Use less memory',
    'When the last player leaves, PillowMC gives spare memory back to your computer.',
  ],
  [
    'hopper',
    'Keep your builds',
    'Bring your Spigot worlds, Bukkit plugins, and redstone farms. Friends can join with a regular Minecraft client.',
  ],
]
const guides = [
  'Install or migrate a server',
  'Adjust pillow.yml settings',
  'Manage your server in game',
  'Tune Java and small hosts',
  'Save space on disk',
  'See how we tested',
  'Build from source and use the API',
]

export function Home() {
  return (
    <div className="wrap home">
      <div className="hero">
        <div className="intro">
          <a className="compat" href="#downloads">
            <span className="compat-dot" aria-hidden="true" />
            <span>
              Minecraft {data.versions.at(-1)?.minecraft} – {latest}
            </span>
            <span className="compat-sep" aria-hidden="true" />
            <span className="compat-note">Drop-in Spigot fork</span>
          </a>
          <h1>
            Pillow<span>MC</span>
          </h1>
          <p className="pitch">A faster, lighter Minecraft server.</p>
          <p>
            Swap your Spigot JAR and keep your worlds, plugins, and redstone builds. Start faster, explore new
            terrain sooner, and use less memory.
          </p>
          <div className="actions">
            <a className="button primary" href="#downloads">
              <svg
                width="18"
                height="18"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                strokeWidth="2"
                strokeLinecap="round"
                strokeLinejoin="round"
                aria-hidden="true"
              >
                <path d="M12 3v12m-5-5 5 5 5-5M4 16v4h16v-4" />
              </svg>
              {`Download ${latest}`}
            </a>
            <a className="button" href="#benchmarks">
              See benchmarks
            </a>
            <Link className="inline" to="/wiki">
              Read the Wiki →
            </Link>
          </div>
          <CopyBlock>{quickStart}</CopyBlock>
        </div>
        <BenchmarkConsole />
      </div>
      <section id="why">
        <h2>Why PillowMC?</h2>
        <div className="three">
          {features.map(([icon, title, body]) => (
            <div key={icon} className="feature">
              <img width="48" height="48" alt="" src={asset(icon + '.svg')} />
              <h3>{title}</h3>
              <p>{body}</p>
            </div>
          ))}
        </div>
      </section>
      <Downloads />
      <Benchmarks />
      <Estimator />
      <section className="section" id="wiki-hub">
        <span className="eyebrow">PillowMC Wiki</span>
        <h2>Server guides</h2>
        <div className="guides">
          {articles.map((page, i) => (
            <Link key={page.path} to={page.path}>
              <div>
                {page.label}
                <small>{guides[i]}</small>
              </div>
              <span>→</span>
            </Link>
          ))}
        </div>
      </section>
    </div>
  )
}
