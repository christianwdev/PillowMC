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
      <span className="eyebrow">Benchmarks</span>
      <h2>Compare performance</h2>
      <div className="panel">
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
        </div>
        <div role="tabpanel" id="chart" aria-labelledby={'tab-' + metric} tabIndex={0}>
          {rows.length ? (
            <>
              <div className="row">
                <h3>{caption}</h3>
                <span className="pill">{metric === 'generation' ? '↑ Higher' : '↓ Lower'} is better</span>
              </div>
              <small>
                Minecraft {chartVersion} · {isPi ? 'Raspberry Pi 4' : 'Ryzen 9 9900X'}
              </small>
              <ul className="bars" aria-label={caption}>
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
          <div className="row">
            <Link to="/wiki/benchmarks#methodology">Test methodology →</Link>
            {poster && (
              <a download href={asset('pillowmc-' + poster + '.svg')}>
                ↓ Download SVG poster
              </a>
            )}
          </div>
        </div>
      </div>
    </section>
  )
}

export function Estimator() {
  const [host, setHost] = useState<Host>('ryzen')
  const [version, select] = useState(data.versions[0].minecraft)
  const [radius, setRadius] = useState('5000')
  const measured = host === 'ryzen' ? measuredVersions.find((v) => v.minecraft === version)?.cps : null
  const rate = measured ?? data[host].generation.pillow
  const result = estimate(radius === '' ? NaN : Number(radius), rate)
  return (
    <section className="section" id="estimate">
      <span className="eyebrow">Pregen time estimator</span>
      <h2>Plan your world</h2>
      <p>
        Generate the land around spawn before friends join. The radius is the number of blocks from the center
        to each edge of the square.
      </p>
      <div className="panel">
        <div className="three">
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
              onChange={(e) => setRadius(e.target.value)}
            />
          </label>
        </div>
        {result ? (
          <>
            <div className="estimate row" aria-live="polite">
              <div>
                <small>Chunks including both edges</small>
                <h3>{result.chunks.toLocaleString('en-US')}</h3>
              </div>
              <div>
                <small>Estimated time</small>
                <h3>{result.time}</h3>
              </div>
              <div>
                <small>Chunks per second</small>
                <h3>{rate.toLocaleString('en-US', { minimumFractionDigits: 1 })}</h3>
              </div>
            </div>
            <small>
              Measured on Minecraft {measured ? version : data.reference} with{' '}
              {host === 'ryzen' ? 'a Ryzen 9 9900X' : 'a Raspberry Pi 4'}.
              {!measured &&
                version !== data.reference &&
                ' Used as a guide because this version has no matching test yet.'}{' '}
              Actual times vary.
            </small>
            <CopyBlock key={result.command} label="Copy command">
              {result.command}
            </CopyBlock>
          </>
        ) : (
          <p role="alert">Enter a whole number from 0 to 100,000.</p>
        )}
      </div>
    </section>
  )
}
