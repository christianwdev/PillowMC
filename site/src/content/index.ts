import type { Article } from './types'
import start from './start'
import configuration from './configuration'
import commands from './commands'
import tuning from './tuning'
import storage from './storage'
import benchmarks from './benchmarks'
import developers from './developers'

export const articles: Article[] = [start, configuration, commands, tuning, storage, benchmarks, developers]
export const home = {
  path: '/',
  title: 'PillowMC · A faster Minecraft server',
  description:
    'Run a Minecraft Java server with your Spigot worlds and Bukkit plugins. Download PillowMC, compare performance, and plan your next world.',
}
export const pages = [home, ...articles]
export const domain = 'https://pillowmc.net'
export const asset = (file: string) => import.meta.env.BASE_URL + file
