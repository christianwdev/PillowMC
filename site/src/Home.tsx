import { Link } from 'react-router'
import { articles, asset } from './content'
import { Benchmarks, Estimator } from './Benchmarks'
import { Downloads } from './Downloads'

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
        <div>
          <span className="eyebrow">
            <i /> Minecraft Java Edition
          </span>
          <h1>
            A faster home
            <br />
            for <em>your world.</em>
          </h1>
          <p>
            PillowMC is a drop-in replacement for Spigot. Run your Minecraft server with less memory and keep
            the worlds and plugins you love.
          </p>
          <div className="row">
            <a className="button primary" href="#downloads">
              ↓ Download 26.4.1
            </a>
            <Link className="button" to="/wiki">
              Read the wiki →
            </Link>
          </div>
        </div>
        <div className="land" aria-hidden="true">
          <svg viewBox="0 0 460 290" fill="currentColor">
            <defs>
              <path id="cloud" d="M0 12h8V6h10V0h14v5h7v7h13v6H0z" />
            </defs>
            <use href="#cloud" x="27" y="64" />
            <use href="#cloud" x="350" y="20" />
            <use href="#cloud" x="383" y="99" />
            <path
              className="stars"
              d="M128 38h4v5h5v4h-5v5h-4v-5h-5v-4h5zM323 62h3v4h4v3h-4v4h-3v-4h-4v-3h4zM68 100h4v4h-4zM286 23h4v4h-4zM413 163h4v4h-4z"
            />
          </svg>
          <img src={asset('terrain.svg')} width="462" height="278" alt="" />
        </div>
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
