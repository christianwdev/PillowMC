import { useEffect, useState } from 'react'
import { Link } from 'react-router'
import { CopyBlock } from './CopyBlock'
import { Select } from './Select'
import { mergeBuilds, publishedBuilds, releaseChannel } from './releases.mjs'
import { launchCommand } from './tools.mjs'

type Build = {
  jar: string
  tag: string
  date: string
  publishedMs: number
  prerelease: boolean
  commit?: string
  history: string
  sha?: string
  checksum?: string
  changelog: string
  download: string
}
type Version = { minecraft: string; java: string; jar: string; source: string; builds: Build[] }
declare const __RELEASES__: { repo: string; versions: Version[] }
const catalog = __RELEASES__

function Release({ build }: { build: Build }) {
  return (
    <>
      <div className="row">
        <h3>{build.tag}</h3>
        <span className="pill">{releaseChannel(build)}</span>
      </div>
      <div className="row meta">
        <time dateTime={build.date}>{build.date}</time>
        <a href={build.history}>{build.commit?.slice(0, 7) ?? 'Commits'}</a>
        <a href={build.changelog}>Changelog ↗</a>
      </div>
      <a className="button primary" href={build.download}>
        ↓ Download JAR
      </a>
      {build.sha ? (
        <>
          <small>SHA-256</small>
          <CopyBlock key={build.sha} label="Copy hash">
            {build.sha}
          </CopyBlock>
        </>
      ) : (
        build.checksum && <a href={build.checksum}>Download SHA-256</a>
      )}
    </>
  )
}

export function Downloads() {
  const [versions, setVersions] = useState(catalog.versions)
  const [selected, select] = useState(versions[0].minecraft)
  const [platform, setPlatform] = useState('unix')
  const [heap, setHeap] = useState('4G')
  const [profile, setProfile] = useState('auto')
  const [source, setSource] = useState('Saved releases')
  const version = versions.find((v) => v.minecraft === selected)!
  const [latest, ...older] = version.builds
  const command = launchCommand({ platform, heap, profile, jar: latest?.jar ?? version.jar })

  useEffect(() => {
    const controller = new AbortController()
    fetch('https://api.github.com/repos/' + catalog.repo + '/releases?per_page=100', {
      signal: controller.signal,
    })
      .then((response) => (response.ok ? response.json() : null))
      .then((rows) => {
        if (!Array.isArray(rows) || !rows.length) return
        const merged = catalog.versions.map((v) => {
          const fresh = publishedBuilds(rows, catalog.repo, v)
          return fresh.length ? { ...v, builds: mergeBuilds(v.builds, fresh) } : v
        })
        if (merged.some((version, i) => version !== catalog.versions[i])) {
          setVersions(merged)
          setSource('Checked GitHub Releases')
        }
      })
      .catch(() => {
        /* Keep the prerendered release catalog offline. */
      })
    return () => controller.abort()
  }, [])

  return (
    <section className="section" id="downloads">
      <div className="heading">
        <div>
          <span className="eyebrow">Downloads</span>
          <h2>Start your server</h2>
        </div>
        <label>
          Minecraft version
          <Select value={selected} onChange={(e) => select(e.target.value)}>
            {versions.map((v) => (
              <option key={v.minecraft}>{v.minecraft}</option>
            ))}
          </Select>
        </label>
      </div>
      <div className="pair">
        <div className="panel release" key={selected}>
          <small>Latest · {source}</small>
          {latest ? <Release build={latest} /> : <a href={version.source}>Build from source</a>}
          {latest && latest.jar !== version.jar && (
            <small className="filename">
              The launch builder uses the downloaded filename. For the quick start, rename the file to{' '}
              <code>{version.jar}</code>.
            </small>
          )}
          {older.length > 0 && (
            <details>
              <summary>Release history ({older.length})</summary>
              {older.map((build) => (
                <div className="past" key={build.tag}>
                  <Release build={build} />
                </div>
              ))}
            </details>
          )}
        </div>
        <div className="panel">
          <h3>Launch builder</h3>
          <p>
            Use <strong>Java {version.java}</strong> for Minecraft {selected}. Run this in the folder where
            you saved the JAR.
          </p>
          <label>
            Operating system
            <Select value={platform} onChange={(e) => setPlatform(e.target.value)}>
              <option value="unix">Linux / macOS / Pi</option>
              <option value="windows">Windows PowerShell</option>
            </Select>
          </label>
          <div className="fields">
            <label>
              RAM
              <Select value={heap} onChange={(e) => setHeap(e.target.value)}>
                {['512M', '1G', '2G', '4G', '8G'].map((v) => (
                  <option key={v}>{v}</option>
                ))}
              </Select>
            </label>
            <label>
              Profile
              <Select value={profile} onChange={(e) => setProfile(e.target.value)}>
                <option value="auto">Auto (default)</option>
                <option value="standard">Standard</option>
              </Select>
            </label>
          </div>
          <CopyBlock key={command} label="Copy command">
            {command}
          </CopyBlock>
          <small>
            {profile === 'standard'
              ? 'Startup caching is off.'
              : 'Java 25+ saves startup work for next time. Java 21 skips this step.'}
          </small>
          <Link className="inline" to="/wiki#quick-start">
            First run and setup →
          </Link>
        </div>
      </div>
    </section>
  )
}
