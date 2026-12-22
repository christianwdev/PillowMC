import { useEffect, useState } from 'react'
import { Link } from 'react-router'
import { CopyBlock } from './CopyBlock'
import { Select } from './Select'
import { mergeBuilds, publishedBuilds, recommendedBuild, releaseChannel } from './releases.mjs'
import { launchCommand } from './tools.mjs'
import { catalog, type Build } from './catalog'

function Release({ build }: { build: Build }) {
  return (
    <>
      <div className="row build">
        <h3>{build.tag}</h3>
        <span>{releaseChannel(build)}</span>
      </div>
      <code className="filename">{build.jar}</code>
      <div className="row meta">
        <time dateTime={build.date}>{build.date}</time>
        <a href={build.history}>{build.commit?.slice(0, 7) ?? 'Commits'}</a>
        <a href={build.changelog}>Changelog ↗</a>
      </div>
      <a className="button primary" href={build.download}>
        <svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2"
          strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
          <path d="M12 3v12m-5-5 5 5 5-5M4 16v4h16v-4" />
        </svg>
        Download JAR
      </a>
      {build.sha ? (
        <details className="checksum">
          <summary>SHA-256 checksum</summary>
          <CopyBlock key={build.sha} label="Copy hash">
            {build.sha}
          </CopyBlock>
        </details>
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
  const latest: Build | undefined = recommendedBuild(version.builds)
  const candidate = version.builds[0]?.prerelease && version.builds[0] !== latest ? version.builds[0] : undefined
  const older = version.builds.filter((build) => build !== latest && build !== candidate)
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
        <h2>Downloads</h2>
        <label>
          Minecraft version
          <Select value={selected} onChange={(e) => select(e.target.value)}>
            {versions.map((v) => (
              <option key={v.minecraft}>{v.minecraft}</option>
            ))}
          </Select>
        </label>
      </div>
      <div className="setup">
        <div className="release" key={selected}>
          <small>{latest ? `Latest build · ${source}` : source}</small>
          {latest ? <Release build={latest} /> : <a href={version.source}>Build from source</a>}
          {candidate && (
            <details>
              <summary>Test the next release ({candidate.tag})</summary>
              <p>This is a pre-release. Back up your worlds before you try it.</p>
              <div className="past">
                <Release build={candidate} />
              </div>
            </details>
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
        <div className="launch">
          <h3>Launch command</h3>
          <p>
            Run this in the server folder with <strong>Java {version.java}</strong>.
          </p>
          <div className="fields">
            <label>
              Operating system
              <Select value={platform} onChange={(e) => setPlatform(e.target.value)}>
                <option value="unix">Linux / macOS / Pi</option>
                <option value="windows">Windows PowerShell</option>
              </Select>
            </label>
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
          <CopyBlock key={command} label="Copy launch command" compact>
            {command}
          </CopyBlock>
          <small>
            {profile === 'standard'
              ? 'Startup caching is off.'
              : version.java === '21+'
                ? 'Startup caching requires Java 25 or newer.'
                : 'The first launch builds a cache for faster restarts.'}
          </small>
          {latest && version === versions[0] && latest.jar !== version.jar && (
            <small>For the shorter command at the top of this page, rename the JAR to <code>{version.jar}</code>.</small>
          )}
          <Link className="inline" to="/wiki#quick-start">
            First run and setup →
          </Link>
        </div>
      </div>
    </section>
  )
}
