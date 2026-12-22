export function releaseChannel(build) {
  if (!build.prerelease) return 'Stable'
  if (/(?:^|[-.])rc(?=\d|[-.]|$)/i.test(build.tag)) return 'RC'
  if (/(?:^|[-.])(?:beta|b)(?=\d|[-.]|$)/i.test(build.tag)) return 'Beta'
  return 'Pre-release'
}

export function publishedBuilds(releases, repo, version) {
  const base = 'https://github.com/' + repo
  const rows = []
  for (const release of releases) {
    const tag = release?.tag_name
    const publishedMs = typeof release?.published_at === 'string' ? Date.parse(release.published_at) : NaN
    if (
      release?.draft ||
      typeof tag !== 'string' ||
      !/^[\w-][\w.-]*$/.test(tag) ||
      !Array.isArray(release.assets) ||
      !Number.isFinite(publishedMs)
    )
      continue
    const root = base + '/releases/download/' + tag + '/'
    const find = (name) =>
      release.assets.find(
        (asset) =>
          asset?.name === name &&
          asset.browser_download_url === root + name &&
          (!asset.state || asset.state === 'uploaded'),
      )
    const jar = find('pillowmc-' + version.minecraft + '-' + tag + '.jar') || find(version.jar)
    if (!jar) continue
    const notes = typeof release.body === 'string' ? release.body : ''
    const target = release.target_commitish
    const commit =
      notes.match(/\bCommit\W+([0-9a-f]{7,40})\b/i)?.[1] ||
      (typeof target === 'string' && /^[0-9a-f]{7,40}$/i.test(target) ? target : null)
    const digest = typeof jar.digest === 'string' ? jar.digest : ''
    const sha =
      digest.match(/^sha256:([0-9a-f]{64})$/i)?.[1] ||
      notes
        .split('\n')
        .find((line) => line.includes(jar.name) && /sha-256/i.test(line))
        ?.match(/\b[0-9a-f]{64}\b/i)?.[0]
    rows.push({
      jar: jar.name,
      tag,
      date: release.published_at.slice(0, 10),
      publishedMs,
      prerelease: Boolean(release.prerelease),
      commit,
      history: base + (commit ? '/commit/' + commit : '/commits/' + tag),
      sha,
      checksum: find(jar.name + '.sha256')?.browser_download_url,
      changelog: base + '/releases/tag/' + tag,
      download: jar.browser_download_url,
    })
  }
  rows.sort((a, b) => b.publishedMs - a.publishedMs)
  return rows
}

// A newer pre-release must not replace the last Stable build as the main download.
export function recommendedBuild(builds) {
  return builds.find((build) => !build.prerelease) ?? builds[0]
}

export function latestBuildsByVersion(releases, repo, versions) {
  const latest = {}
  for (const version of versions) {
    const build = recommendedBuild(publishedBuilds(releases || [], repo, version))
    if (build) latest[version.minecraft] = build
  }
  return latest
}

// Merge per version and tag so a partial API response can't erase offline history.
export function mergeBuilds(local, fresh) {
  const builds = new Map(local.map((build) => [build.tag, build]))
  for (const build of fresh) builds.set(build.tag, build)
  return [...builds.values()].sort((a, b) => b.publishedMs - a.publishedMs)
}

export function releaseCatalog(catalog, snapshot) {
  const versions = catalog.versions.map((version) => {
    const parse = (rows) => publishedBuilds(rows, catalog.repo, version)
    const builds = mergeBuilds(parse(catalog.published), Array.isArray(snapshot) ? parse(snapshot) : [])
    return {
      minecraft: version.minecraft,
      java: version.java,
      jar: version.jar,
      source: version.latest.source,
      builds,
    }
  })
  return { repo: catalog.repo, versions }
}
