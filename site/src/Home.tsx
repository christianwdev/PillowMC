import { Link } from 'react-router'
import { asset } from './content'
import { WikiNav } from './Wiki'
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
  ['block', 'Terrain', 'Generate chunks as players explore, or prepare the area around spawn before opening the server.', '/#estimate'],
  ['memory', 'Memory', 'PillowMC releases spare memory when the last player disconnects.', '/wiki/tuning#raspberry-pi'],
  ['hopper', 'Compatibility', 'Keep your Bukkit plugins and redstone builds. Players can join with a regular Minecraft client.', '/wiki#migration'],
]

export function Home() {
  return (
    <div className="wrap home">
      <div className="hero">
        <div className="night-sky" aria-hidden="true" />
        <div className="intro">
          <a className="compat" href="#downloads">
            <span className="compat-dot" aria-hidden="true" />
            <span>
              Minecraft {data.versions.at(-1)?.minecraft} – {latest}
            </span>
          </a>
          <h1>
            Pillow<span>MC</span>
          </h1>
          <p className="pitch">A faster, lighter Minecraft server.</p>
          <p>
            A drop-in Spigot fork that loads chunks faster and uses less memory. Keep your worlds, plugins,
            and redstone builds.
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
              <svg width="19" height="19" viewBox="0 0 20 20" fill="none" stroke="currentColor"
                strokeWidth="2" strokeLinecap="round" aria-hidden="true">
                <path d="M4 16v-5m6 5V4m6 12V8" />
              </svg>
              See benchmarks
            </a>
          </div>
          <CopyBlock compact label="Copy launch command">{quickStart}</CopyBlock>
        </div>
        <picture className="terrain">
          <source media="(prefers-reduced-motion: no-preference)" srcSet={asset('terrain.svg#generate')} />
          <img src={asset('terrain.svg')} alt="" width="462" height="278" fetchPriority="high" />
        </picture>
      </div>
      <BenchmarkConsole />
      <section id="why" className="section split">
        <div>
          <h2>Why PillowMC?</h2>
          <p>Already running Spigot? Back up the server, swap the JAR, and leave your worlds and plugins where they are.</p>
          <Link className="inline" to="/wiki#migration">Migration checklist →</Link>
        </div>
        <div className="features">
          {features.map(([icon, title, body, path]) => (
            <Link key={icon} to={path}>
              <span className={`feature-icon ${icon}`} aria-hidden="true" />
              <div>
                <h3>{title}</h3>
                <p>{body}</p>
              </div>
              <span aria-hidden="true">→</span>
            </Link>
          ))}
        </div>
      </section>
      <Downloads />
      <Benchmarks />
      <Estimator />
      <section className="section" id="wiki-hub">
        <WikiNav directory />
      </section>
    </div>
  )
}
