export function launchCommand({ platform, heap, profile, jar }) {
  const file = platform === 'windows' ? '.\\' + jar : jar
  const standard = profile === 'standard' ? ' -Dpillowmc.autoAot=false' : ''
  return 'java -Xmx' + heap + standard + ' -jar ' + file + ' --nogui'
}

export function estimate(radius, cps) {
  if (!Number.isInteger(radius) || radius < 0 || radius > 100000) return null
  const chunks = (Math.floor(radius / 16) - Math.floor(-radius / 16) + 1) ** 2
  const seconds = Math.round(chunks / cps)
  const hours = Math.floor(seconds / 3600)
  const minutes = Math.floor(seconds / 60) % 60
  const time =
    seconds < 1
      ? '< 1s'
      : [hours && hours + 'h', minutes && minutes + 'm', (seconds % 60) + 's'].filter(Boolean).join(' ')
  return { chunks, time, command: '/pillow pregen 0 0 ' + radius + ' world' }
}
