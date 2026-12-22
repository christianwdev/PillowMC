export type Build = {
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
export const catalog = __RELEASES__
