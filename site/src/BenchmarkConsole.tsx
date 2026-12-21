import { useState } from 'react'
import { asset } from './content'
import data from './data/benchmarks.json'

const modes = ['Worldgen & Boot', 'Memory & Startup', 'Raspberry Pi 4']
const { ryzen, pi4, reference, legacyReference } = data
type Run = { minecraft: string; cps: number; run: { chunks: number; seconds: number; boot: number } }
const versions: (Run | { minecraft: string; cps: number | null; run: null })[] = data.versions
const runs = versions.filter((row): row is Run => row.run !== null)
const number = (n: number, digits = 1) =>
  n.toLocaleString('en-US', { minimumFractionDigits: digits, maximumFractionDigits: digits })

function SpeedPlot({ selected, onSelect }: { selected: Run; onSelect: (run: Run) => void }) {
  const max = Math.max(...runs.map((v) => v.cps))
  const points = runs.map(({ cps }, i) => ({
    x: 100 * i + 50,
    y: 74 - (cps / max) * 62,
  }))
  const line = points.map(({ x, y }) => `${x},${y}`).join(' ')
  const width = runs.length * 100
  return (
    <div className="speed" role="group" aria-label="Chunks per second by Minecraft version">
      <svg viewBox={`0 0 ${width} 80`} preserveAspectRatio="none" aria-hidden="true">
        <defs>
          <linearGradient id="speed-fill" x2="0" y2="1">
            <stop stopColor="currentColor" stopOpacity=".26" />
            <stop offset="1" stopColor="currentColor" stopOpacity="0" />
          </linearGradient>
        </defs>
        <polygon points={`50,80 ${line} ${width - 50},80`} fill="url(#speed-fill)" />
        <polyline points={line} stroke="currentColor" strokeWidth="2" fill="none" pathLength="1" />
        {points.map(({ x, y }, i) => (
          <g key={x}>
            {selected === runs[i] && <circle cx={x} cy={y} r="11" fill="currentColor" opacity=".26" />}
            <circle
              cx={x}
              cy={y}
              r="4"
              fill={selected === runs[i] ? 'currentColor' : '#0d2631'}
              stroke="currentColor"
              strokeWidth="2"
            />
          </g>
        ))}
      </svg>
      {runs.map((v) => (
        <button
          key={v.minecraft}
          aria-pressed={selected === v}
          title={`${number(v.cps)} chunks per second`}
          onClick={() => onSelect(v)}
        >
          {v.minecraft}
        </button>
      ))}
    </div>
  )
}

type Reading = [string, string, string]
function readings(mode: number, selected?: Run): Reading[] {
  if (mode === 2)
    return [
      ['World gen', number(pi4.generation.pillow, 2), 'ch/s'],
      ['Peak RAM', number(pi4.memory.pillow), 'MiB'],
      ['Startup', number(pi4.startup.pillow, 2), 's'],
    ]
  if (mode === 1)
    return [
      ['Idle RAM', number(ryzen.memory.pillow), 'MiB'],
      ['Less than Spigot', number(100 * (1 - ryzen.memory.pillow / ryzen.memory.stock), 0), '%'],
      ['Warm boot', number(ryzen.startup.pillow, 2), 's'],
    ]
  if (!selected)
    return [
      ['World gen', number(ryzen.generation.pillow), 'ch/s'],
      ['Idle RAM', number(ryzen.memory.pillow), 'MiB'],
      ['Warm boot', number(ryzen.startup.pillow, 2), 's'],
    ]
  return [
    ['World gen', number(selected.cps), 'ch/s'],
    [number(selected.run.chunks, 0) + ' chunks', number(selected.run.seconds, 2), 's'],
    ['Startup', number(selected.run.boot, 3), 's'],
  ]
}

export function BenchmarkConsole() {
  const [mode, setMode] = useState(0)
  const [selected, select] = useState(runs[0])
  const version = mode === 0 && selected ? selected.minecraft : mode === 2 ? legacyReference : reference
  return (
    <div className="console" role="group" aria-label="Benchmark console">
      <div className="titlebar">
        <span className="dots" aria-hidden="true" />
        <span>pillowmc / benchmark</span>
        <span className="verified">Verified</span>
      </div>
      <div className="plot">
        <svg className="sky" viewBox="0 0 560 300" fill="currentColor" aria-hidden="true">
          <path d="M42 91h11v-8h13v-8h19v7h9v9h14v7H42zM432 70h10v-6h13v-7h14v6h10v7h12v6h-59z" />
          <path
            className="stars"
            d="M135 47h4v5h5v4h-5v5h-4v-5h-5v-4h5zM495 139h4v4h4v4h-4v4h-4v-4h-4v-4h4zM54 158h4v4h-4zM381 33h4v4h-4zM407 108h4v4h-4zM108 120h4v4h-4z"
          />
        </svg>
        <img src={asset('terrain.svg')} width="462" height="278" alt="" />
        <div className="plot-caption">
          <span>MC {version}</span>
          <span>{mode === 2 ? 'Raspberry Pi 4' : 'Ryzen 9 9900X'}</span>
        </div>
        {mode === 0 && selected && <SpeedPlot selected={selected} onSelect={select} />}
      </div>
      <dl className="readings" aria-live="polite" aria-atomic="true">
        {readings(mode, selected).map(([label, value, unit]) => (
          <div key={label}>
            <dt>{label}</dt>
            <dd>
              {value} <span>{unit}</span>
            </dd>
          </div>
        ))}
      </dl>
      <div className="modes" role="group" aria-label="Benchmark summary">
        {modes.map((name, i) => (
          <button key={name} aria-pressed={mode === i} onClick={() => setMode(i)}>
            {name}
          </button>
        ))}
      </div>
    </div>
  )
}
