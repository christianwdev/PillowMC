import { useState } from 'react'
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

const icons = [
  'M12 2 2 7v10l10 5 10-5V7L12 2ZM2 7l10 5 10-5M12 12v10',
  'M9 2h6m-3 0v3m7 2 2-2M12 9v4l3 2m5-1a8 8 0 1 1-16 0 8 8 0 1 1 16 0Z',
  'M14 2 4 14h7l-1 8 10-12h-7l1-8Z',
]
const memoryIcon = 'M3 6h18v11H3zM6 17v3m4-3v3m4-3v3m4-3v3M7 10v3m5-3v3m5-3v3'

export function BenchmarkConsole() {
  const [mode, setMode] = useState(0)
  const [selected, select] = useState(runs[0])
  const version = mode === 0 && selected ? selected.minecraft : mode === 2 ? legacyReference : reference
  return (
    <div className="console" role="group" aria-label="Benchmark console">
      <div className="titlebar">
        <h2>
          <svg width="23" height="23" viewBox="0 0 24 24" fill="none" stroke="currentColor"
            strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
            <path d="M2 12h5l3-9 4 18 3-9h5" />
          </svg>
          Benchmark console
        </h2>
        <div className="modes" role="group" aria-label="Benchmark summary">
          {modes.map((name, i) => (
            <button key={name} aria-pressed={mode === i} onClick={() => setMode(i)}>
              {name}
            </button>
          ))}
        </div>
      </div>
      <div className="instruments">
        <dl className="readings" aria-live="polite" aria-atomic="true">
          {readings(mode, selected).map(([label, value, unit], i) => (
            <div key={label}>
              <dt>
                <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor"
                  strokeWidth="1.8" strokeLinejoin="round" strokeLinecap="round" aria-hidden="true">
                  <path d={unit === 'MiB' ? memoryIcon : unit === '%' ? 'M4 6l8 8 8-8M4 12l8 8 8-8' : icons[i]} />
                </svg>
                {label}
              </dt>
              <dd>
                {value} <span>{unit}</span>
              </dd>
            </div>
          ))}
        </dl>
        {mode === 0 && selected && <SpeedPlot selected={selected} onSelect={select} />}
      </div>
      <div className="console-footer">
        <span>MC {version} · {mode === 2 ? 'Raspberry Pi 4' : 'Ryzen 9 9900X'}</span>
        <a href="#benchmarks">Full benchmarks →</a>
      </div>
    </div>
  )
}
