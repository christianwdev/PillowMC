// Pure helpers shared by the static page and its Node tests.
function launchCommands({platform, heap, profile, native, jar, java = '25+'}) {
  const windows = platform === 'windows';
  const java25 = !String(java).startsWith('21');
  const library = windows ? 'C:\\path\\to\\libdeflate.dll' : '/path/to/libdeflate.so.0';
  const args = ['java'];
  if (java25) args.push('-XX:+UseCompactObjectHeaders');
  args.push('-Xms512M', '-Xmx' + heap);
  if (native) args.push('--enable-native-access=ALL-UNNAMED', '"-Dpillowmc.libdeflate=' + library + '"');
  let setup = '';
  if (profile === 'aot' && java25) {
    args.push('-XX:AOTCache=pillow.aot');
    setup = windows
      ? '.\\scripts\\pillow-aot.ps1 -Jar ' + jar + ' -AcceptEula -Heap ' + heap
      : './scripts/pillow-aot.sh --jar ' + jar + ' --accept-eula --heap ' + heap;
    if (native) setup += (windows ? ' -Libdeflate "' : ' --libdeflate "') + library + '"';
  } else if (profile === 'vector') {
    args.push('--add-modules=jdk.incubator.vector');
  }
  return {setup, launch:[...args, '-jar', jar, '--nogui'].join(' ')};
}

function publishedBuilds(releases, repo, version) {
  const base = 'https://github.com/' + repo;
  const rows = [];
  for (const release of releases) {
    const tag = release?.tag_name;
    if (release?.draft || typeof tag !== 'string' || !/^[\w-][\w.-]*$/.test(tag) ||
        !Array.isArray(release.assets) || typeof release.published_at !== 'string' ||
        !Number.isFinite(Date.parse(release.published_at))) continue;
    const root = base + '/releases/download/' + tag + '/';
    const find = name => release.assets.find(asset => asset?.name === name &&
      asset.browser_download_url === root + name && (!asset.state || asset.state === 'uploaded'));
    const jar = find('pillowmc-' + version.minecraft + '-' + tag + '.jar') || find(version.jar);
    if (!jar) continue;
    const notes = typeof release.body === 'string' ? release.body : '';
    const target = release.target_commitish;
    const commit = notes.match(/\bCommit\W+([0-9a-f]{7,40})\b/i)?.[1] ||
      (typeof target === 'string' && /^[0-9a-f]{7,40}$/i.test(target) ? target : null);
    const digest = typeof jar.digest === 'string' ? jar.digest : '';
    const sha = digest.match(/^sha256:([0-9a-f]{64})$/i)?.[1] ||
      notes.split('\n').find(line => line.includes(jar.name) && /sha-256/i.test(line))?.match(/\b[0-9a-f]{64}\b/i)?.[0];
    rows.push({tag, date:release.published_at.slice(0,10), prerelease:release.prerelease,
      commit, history:base + (commit ? '/commit/' + commit : '/commits/' + tag),
      sha, checksum:find(jar.name + '.sha256')?.browser_download_url,
      changelog:base + '/releases/tag/' + tag, download:jar.browser_download_url});
  }
  return rows;
}
