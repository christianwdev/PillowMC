import { useState } from 'react'
import { Link } from 'react-router'
import { CopyBlock } from './CopyBlock'
import { Select } from './Select'
import { asset } from './content'
import data from './data/benchmarks.json'
import { estimate } from './tools.mjs'

const measuredVersions: { minecraft: string; cps: number | null }[] = data.versions
type Host = 'ryzen' | 'pi4'
function HostPicker({ value, change }: { value: Host; change: (host: Host) => void }) {
  return (
    <label>
      Host
      <Select value={value} onChange={(e) => change(e.target.value as Host)}>
        <option value="ryzen">Ryzen 9 9900X</option>
        <option value="pi4">Raspberry Pi 4 (4 GiB)</option>
      </Select>
    </label>
  )
}

const metrics = {
  generation: ['World Generation', 'Chunks generated per second', 'chunks/s', 'world-generation', 'pi4'],
  memory: ['Memory', 'Settled idle RAM (-Xmx2G)', 'MiB', 'memory', 'pi4-memory'],
  startup: ['Startup', 'Warm saved-world boot time (-Xmx2G)', 's', 'aot', 'pi4-startup'],
  gameplay: ['Gameplay', 'Time per tick with 100,000 hoppers', 'ms', 'hoppers'],
  storage: ['Storage', 'World size on disk after saving', 'MiB', 'storage'],
}
type Metric = keyof typeof metrics
const labels: Record<string, string> = {
  pillow: 'PillowMC',
  paper: 'Paper',
  c2me: 'Fabric + Chunky',
  vanilla: 'Vanilla',
  spigot: 'Stock Spigot',
  stock: 'Stock Spigot',
  standard: 'PillowMC standard',
  fixed: 'PillowMC level 6',
}

export function Benchmarks() {
  const [host, setHost] = useState<Host>('ryzen')
  const [metric, setMetric] = useState<Metric>('generation')
  const [name, title, unit, desktop, pi] = metrics[metric]
  const poster = host === 'ryzen' ? desktop : pi
  const values: Partial<Record<Metric, Record<string, number>>> = data[host]
  const rows = Object.entries(values[metric] ?? {})
  const max = Math.max(...rows.map(([, n]) => n))
  const isPi = host === 'pi4'
  const caption = isPi && metric === 'memory'
    ? 'Peak RAM while loading and releasing 1,024 chunks'
    : isPi && metric === 'startup'
      ? 'Time until the server is ready'
      : title
  const chartVersion = isPi || metric === 'gameplay' || metric === 'storage' ? data.legacyReference : data.reference
  const names = { ...labels }
  if (metric === 'generation') names.paper = 'Paper + Chunky'
  if (metric === 'startup' && !isPi) names.pillow = 'PillowMC (Auto-AOT)'
  if (metric === 'storage') names.pillow = 'PillowMC adaptive'
  function move(index: number, key: string) {
    const keys = Object.keys(metrics) as Metric[]
    const next = key === 'ArrowRight' ? index + 1 : key === 'ArrowLeft' ? index - 1 : null
    if (next === null) return
    const id = keys[(next + keys.length) % keys.length]
    setMetric(id)
    document.getElementById('tab-' + id)?.focus()
  }
  return (
    <section className="section" id="benchmarks">
      <div className="heading">
        <h2>Benchmarks</h2>
        <div className="row chart-controls">
          <HostPicker value={host} change={setHost} />
          <label className="metric-picker">
            Metric
            <Select value={metric} onChange={(e) => setMetric(e.target.value as Metric)}>
              {Object.entries(metrics).map(([key, [title]]) => (
                <option key={key} value={key}>
                  {title}
                </option>
              ))}
            </Select>
          </label>
        </div>
      </div>
      <div className="explorer">
        <div role="tablist" aria-label="Metric">
          {(Object.keys(metrics) as Metric[]).map((key, i) => (
            <button
              role="tab"
              id={'tab-' + key}
              aria-controls="chart"
              key={key}
              aria-selected={metric === key}
              tabIndex={metric === key ? 0 : -1}
              onClick={() => setMetric(key)}
              onKeyDown={(e) => move(i, e.key)}
            >
              {metrics[key][0]}
            </button>
          ))}
        </div>
        <div role="tabpanel" id="chart" aria-labelledby={'tab-' + metric} tabIndex={0}>
          {rows.length ? (
            <>
              <div className="row chart-title">
                <h3>{caption}</h3>
                <span className="direction">{metric === 'generation' ? '↑ Higher' : '↓ Lower'} is better</span>
              </div>
              <small>
                Minecraft {chartVersion} · {isPi ? 'Raspberry Pi 4' : 'Ryzen 9 9900X'}
              </small>
              <ul key={host + metric} className="bars" aria-label={caption}>
                {rows.map(([label, n]) => (
                  <li key={label} className={label === 'pillow' ? 'highlight' : ''}>
                    <b>{names[label]}</b>
                    <svg viewBox="0 0 100 10" preserveAspectRatio="none" aria-hidden="true">
                      <rect height="10" width={(100 * n) / max} fill="currentColor" />
                    </svg>
                    <strong>
                      {n.toLocaleString('en-US', { maximumFractionDigits: metric === 'storage' ? 2 : 4 })}{' '}
                      {unit}
                    </strong>
                  </li>
                ))}
              </ul>
              {!isPi && metric === 'generation' && measuredVersions.some((row) => row.cps) && (
                <details>
                  <summary>PillowMC generation by version</summary>
                  <p>Separate runs on the Ryzen 9 9900X, in chunks per second.</p>
                  <ul>
                    {measuredVersions.map(({ minecraft, cps }) => (
                      <li key={minecraft}>
                        <strong>{minecraft}</strong> ·{' '}
                        {cps?.toLocaleString('en-US', { minimumFractionDigits: 1 }) ?? 'No measurement'}
                      </li>
                    ))}
                  </ul>
                </details>
              )}
            </>
          ) : (
            <p>
              No verified {name.toLowerCase()} results for Raspberry Pi 4 yet. Choose Ryzen 9 9900X to see
              this test.
            </p>
          )}
          <div className="row sources">
            <Link to="/wiki/benchmarks#methodology">Test methodology →</Link>
            {poster && (
              <a download href={asset('pillowmc-' + poster + '.svg')}>
                Download chart (SVG) ↓
              </a>
            )}
          </div>
        </div>
      </div>
    </section>
  )
}

// Keep the square readable at small radii and zoom out in powers of ten.
function Coverage({ radius }: { radius: number }) {
  const scale = Math.max(10, 10 ** Math.ceil(Math.log10(radius || 1)))
  const extent = (radius / scale) * 94
  return (
    <svg className="coverage" viewBox="0 0 252 240" role="img"
      aria-label={`Square from −${radius} to +${radius} blocks on both axes, centered on 0, 0`}>
      <defs>
        <pattern id="grid" width="9.4" height="9.4" x="126" y="105" patternUnits="userSpaceOnUse">
          <path d="M0 9.4V0H9.4" fill="none" stroke="currentColor" strokeWidth="0.8" opacity=".42" />
        </pattern>
      </defs>
      <rect x="32" y="11" width="188" height="188" fill="url(#grid)" stroke="currentColor" strokeOpacity=".4" />
      <path d="M24 105H228M126 3V207" stroke="currentColor" strokeDasharray="3 3" opacity=".65" />
      <g className="area">
        <rect x={126 - extent} y={105 - extent} width={extent * 2} height={extent * 2}
          fill="currentColor" fillOpacity=".14" stroke="currentColor" strokeWidth="1.5" />
        <path d={`M126 105h${extent}m0 -4v8`} stroke="currentColor" strokeWidth="2" />
        <circle cx="126" cy="105" r="3.5" fill="currentColor" />
      </g>
      <text x="126" y="95">0, 0</text>
      <text x="126" y="227">{(scale / 10).toLocaleString('en-US')} {scale === 10 ? 'block' : 'blocks'} per grid step</text>
    </svg>
  )
}

export function Estimator() {
  const [host, setHost] = useState<Host>('ryzen')
  const [version, select] = useState(data.versions[0].minecraft)
  const [radius, setRadius] = useState('5000')
  const measured = host === 'ryzen' ? measuredVersions.find((v) => v.minecraft === version)?.cps : null
  const rate = measured ?? data[host].generation.pillow
  const tested = measured ? version : host === 'pi4' ? data.legacyReference : data.reference
  const result = estimate(radius === '' ? NaN : Number(radius), rate)
  return (
    <section className="section" id="estimate">
      <h2>Pregeneration time</h2>
      <p>How long will it take to generate a square of terrain around 0, 0?</p>
      <div className="planner">
        <div className="parameters">
          <HostPicker value={host} change={setHost} />
          <label>
            Minecraft version
            <Select value={version} onChange={(e) => select(e.target.value)}>
              {data.versions.map((v) => (
                <option key={v.minecraft}>{v.minecraft}</option>
              ))}
            </Select>
          </label>
          <label>
            Radius in blocks
            <input
              type="number"
              min="0"
              max="100000"
              required
              value={radius}
              aria-invalid={!result}
              aria-describedby="radius-hint"
              onChange={(e) => setRadius(e.target.value)}
            />
          </label>
          <small id="radius-hint">Distance from the center to each edge.</small>
        </div>
        {result ? (
          <>
            <Coverage radius={Number(radius)} />
            <div className="estimate">
              <div aria-live="polite" aria-atomic="true">
                <small>Estimated time</small>
                <strong>{result.time}</strong>
                <p>{result.chunks.toLocaleString('en-US')} chunks at {rate.toLocaleString('en-US')} chunks/s</p>
              </div>
              <small>
                Based on Minecraft {tested} on {host === 'ryzen' ? 'a Ryzen 9 9900X' : 'a Raspberry Pi 4'}.
                {tested !== version && ` No matching test for ${version}.`}
              </small>
              <CopyBlock key={result.command} label="Copy command" compact>
                {result.command}
              </CopyBlock>
            </div>
          </>
        ) : (
          <p role="alert">Enter a whole number from 0 to 100,000.</p>
        )}
      </div>
    </section>
  )
}
