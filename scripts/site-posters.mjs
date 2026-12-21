import { readFileSync, writeFileSync } from 'node:fs';

// Inline the site's pixel icons. Standalone downloads need no external assets or scripts.
function renderPoster(output, {id, title, metric, caption, labels, values, digits, note, art = id, host = 'Minecraft 26.3   /   Ryzen 9 9900X   /   Ubuntu 24.04'}) {
  const iconMap = { packets: 'packet', 'world-generation': 'block', hoppers: 'hopper', pi4: 'block', 'pi4-memory': 'memory' };
  const iconFile = iconMap[art] || art;
  const icon = readFileSync('site/public/' + iconFile + '.svg', 'utf8')
    .replace('<svg ', '<svg x="1090" y="40" width="94" height="94" ');
  const keys = Object.keys(labels);
  const max = Math.max(...keys.map(key => values[key]));
  const height = 342 / keys.length;
  const rows = keys.map((key, i) => {
    const value = values[key];
    const text = value.toLocaleString('en-US', {minimumFractionDigits: digits, maximumFractionDigits: digits});
    const highlight = key === 'pillow' || key === 'scalar' || key.endsWith('-aot');
    const color = highlight ? '#09775f' : '#32234f';
    return `<g transform="translate(58 ${214 + height * (i + 0.5)})" fill="${color}">
      <text y="9" font-size="25" font-weight="bold">${labels[key]}</text>
      <rect x="306" y="-16" width="646" height="32" rx="5" fill="#f3f0fb"/>
      <rect x="306" y="-16" width="${(646 * value / max).toFixed(2)}" height="32" rx="5" fill="${highlight ? color : 'url(#stripe)'}"/>
      <text x="1122" y="9" font-family="monospace" font-size="27" font-weight="bold" text-anchor="end">${text}</text>
    </g>`;
  }).join('\n');
  writeFileSync(output + '/pillowmc-' + id + '.svg', `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1240 700" role="img" aria-labelledby="title desc">
    <title id="title">PillowMC · ${title}</title>
    <desc id="desc">${metric}. ${caption}. ${note}</desc>
    <defs><pattern id="stripe" width="8" height="8" patternUnits="userSpaceOnUse" patternTransform="rotate(45)">
      <rect width="8" height="8" fill="#d8ccff"/><rect width="4" height="8" fill="#bca8f6"/>
    </pattern></defs>
    <rect width="1240" height="700" fill="#faf9ff"/>
    <g font-family="Arial, sans-serif" fill="#281b4b">
      <text x="58" y="60" font-size="25" font-weight="bold" fill="#09775f">PillowMC</text>
      <text x="206" y="60" font-size="20" fill="#64597a">${host}</text>
      <text x="56" y="133" font-size="60" font-weight="bold">${title}</text>
      <text x="58" y="183" font-size="26" fill="#5b4d75">${metric}</text>
      ${icon}
      <rect x="34" y="212" width="1172" height="346" rx="20" fill="white" stroke="#dcd4f0"/>
      ${rows}
      <text x="58" y="603" font-size="22" font-weight="bold">${caption}</text>
      <text x="58" y="645" font-size="20" fill="#5b4d75">${note}</text>
      <text x="1182" y="675" text-anchor="end" font-size="17" fill="#09775f">pillowmc.net</text>
    </g>
  </svg>\n`);
}

export function posters(data, output) {
  const poster = options => renderPoster(output, options);
  poster({id:'world-generation', title:'World generation', metric:'Sustained saved chunks per second  ·  Higher is better',
    caption:'24 logical CPUs  ·  64-chunk radius  ·  Two passes  ·  Save flush included',
    note:'Same Minecraft 26.3 seed with no players. All target chunks verified on disk before shutdown.',
    labels:{pillow:'PillowMC', paper:'Paper + Chunky', c2me:'Fabric + C2ME'},
    values:data.world.many.sustained, digits:2});
  poster({id:'hoppers', title:'100,000 active hoppers', metric:'Median milliseconds per tick  ·  Lower is better',
    caption:'100,000 hoppers  ·  5.7M items moved  ·  Mixed cooking blocks and entities',
    note:'Each hopper feeds its own barrel across 49 chunks. PillowMC matches Stock Spigot smelt parity.',
    labels:{pillow:'PillowMC', vanilla:'Vanilla 26.3', stock:'Stock Spigot'},
    values:data.hopper[100000], digits:2});
  poster({id:'pi4', title:'Raspberry Pi 4 world gen', metric:'Saved chunks per second (625 chunks)  ·  Higher is better',
    host:'Minecraft 26.3   /   Raspberry Pi 4 (ARM64)   /   Java 25',
    caption:'4x Cortex-A72 ARM64  ·  1 GiB heap  ·  625 chunks saved to disk',
    note:'4.07x faster than Stock Spigot (36.37 s vs 147.86 s).',
    labels:{pillow:'PillowMC', stock:'Stock Spigot'},
    values:data.pi4.genCps, digits:2});
  poster({id:'pi4-memory', title:'Raspberry Pi 4 memory', metric:'Peak process memory in MiB (1,024 chunks)  ·  Lower is better',
    host:'Minecraft 26.3   /   Raspberry Pi 4 (ARM64)   /   Java 25',
    caption:'1,024 chunks loaded and released  ·  1 GiB heap  ·  Zero swap',
    note:'37.4% lower peak RAM than Stock Spigot (506.2 vs 808.7 MiB).',
    labels:{pillow:'PillowMC', stock:'Stock Spigot'},
    values:data.pi4.ram1g.peak, digits:1});
  poster({id:'aot', title:'Java 25 AOT startup', metric:'Mean seconds to ready  ·  Lower is better',
    caption:'24 logical CPUs  ·  Two starts per profile  ·  6 GiB heap  ·  No plugins or players',
    note:'Training and library extraction excluded. Direct classpath is experimental and bypasses the Spigot bootstrap.',
    labels:{standard:'Standard JAR', 'bundled-aot':'JAR with AOT', classpath:'Direct classpath', 'classpath-aot':'Direct with AOT'},
    values:data.aot.many.ready, digits:2});
  poster({id:'events', title:'Plugin event dispatch', metric:'Median milliseconds per 500,000 calls  ·  Lower is better',
    caption:'Eight listeners  ·  Six priorities  ·  Four alternating rounds per server',
    note:'PluginManager.callEvent() with matching checksums. Covers the dispatch loop only.',
    labels:{pillow:'PillowMC', stock:'Stock Spigot'}, values:data.events.multi, digits:2});
  poster({id:'memory', title:'Server memory', metric:'Process tree PSS in MiB  ·  Lower is better',
    caption:'1,024 target chunks loaded  ·  Median of three starts  ·  Same saved Vanilla world',
    note:'24 logical CPUs. No players or plugins. Java heap from 512 MiB to 4 GiB. No forced garbage collection.',
    labels:{pillow:'PillowMC', vanilla:'Vanilla', spigot:'Stock Spigot', paper:'Paper'},
    values:data.memory['1024'], digits:2});
  const jvms = {pillow:'PillowMC', vanilla:'Vanilla', spigot:'Stock Spigot'};
  poster({id:'elastic', art:'memory', title:'Tuned 4 GiB heap', metric:'Process tree PSS in MiB  ·  Lower is better',
    caption:'1,024 target chunks loaded  ·  Median of three starts  ·  Same saved Vanilla world',
    note:'24 logical CPUs. Same G1 and glibc settings for each JVM. No players, plugins or forced collections.',
    labels:jvms, values:data.budget.elastic['1024'], digits:2});
  poster({id:'small', art:'memory', title:'512 MiB Java heap limit', metric:'Process tree PSS in MiB  ·  Lower is better',
    caption:'1,024 target chunks loaded  ·  Median of three starts  ·  Same saved Vanilla world',
    note:'Two logical CPUs. Same G1 settings for each JVM. No players or plugins.',
    labels:jvms, values:data.budget.small['1024'], digits:2});
  poster({id:'live', art:'memory', title:'Live Java heap', metric:'Reachable Java objects in MiB  ·  Lower is better',
    caption:'1,024 target chunks loaded  ·  Median of three starts  ·  Same saved Vanilla world',
    note:'24 logical CPUs. No players or plugins. Full GC before each reading. Excludes native allocations and unused heap.',
    labels:jvms, values:data.budget.live['1024'], digits:2});
  poster({id:'packets', title:'Chunk packet encoding', metric:'Packets per second  ·  Higher is better',
    caption:'One logical CPU  ·  Median of three starts  ·  540,000 packets per run  ·  Java 25',
    note:'Includes chunk and light data from 225 loaded chunks. Excludes compression, network delivery and rendering.',
    labels:{pillow:'PillowMC', stock:'Stock Spigot'},
    values:data.packets[1], digits:0});
  poster({id:'tracking', title:'48 players and plugin queries', metric:'Median milliseconds per tick  ·  Lower is better',
    caption:'48 local clients  ·  1,024 armor stands  ·  Four starts per server  ·  Six logical CPUs',
    note:'One tracking pass (10.0x faster) and 48 queries per tick. Stationary clients, 100 measured ticks.',
    labels:{pillow:'PillowMC', stock:'Stock Spigot'},
    values:data.tracking[48].tick50, digits:2});
  poster({id:'wires', title:'Redstone with plugin listeners', metric:'Microseconds per pulse  ·  Lower is better',
    caption:'12 wire blocks  ·  2,048 pulses  ·  Four starts per server  ·  Six logical CPUs',
    note:'Each pulse switches power on and off. Includes physics and redstone callbacks and output checks.',
    labels:{pillow:'PillowMC', stock:'Stock Spigot'},
    values:data.wires.listeners.time, digits:2});
  poster({id:'mobs', title:'640 active mobs', metric:'Median milliseconds per tick  ·  Lower is better',
    caption:'64,000 plugin callbacks  ·  Four starts per server  ·  Six logical CPUs',
    note:'Pigs with AI enabled in 36 force-loaded chunks. No players. 120 warmup ticks and 100 measured ticks.',
    labels:{pillow:'PillowMC', stock:'Stock Spigot'},
    values:data.mobs.tick50, digits:2});
  poster({id:'compression', title:'Chunk packet compression', metric:'Packets per second  ·  Higher is better',
    host:'Minecraft 26.3   /   Ryzen 9 9900X   /   Ubuntu 24.04',
    caption:'One logical CPU  ·  Median of three starts  ·  13,500 timed packets  ·  225 captured Spigot packets',
    note:'Built-in pure-Java FastDeflater: 3.22x faster (21.0 heap B/pkt) with zero native deps; optional libdeflate reaches 3.46x.',
    labels:{pillow:'PillowMC FastDeflate', native:'PillowMC + libdeflate', jdk:'PillowMC JDK', stock:'Stock Spigot'},
    values:data.compression.rate, digits:0});
  poster({id:'pi4-startup', art:'aot', title:'Raspberry Pi 4 startup', metric:'Seconds to start before generation  ·  Lower is better',
    host:'Minecraft 26.3   /   Raspberry Pi 4 (ARM64)   /   Java 25',
    caption:'4x Cortex-A72 ARM64  ·  625-chunk generation test',
    note:'Elapsed startup time, excluding the time to generate and save the target chunks.',
    labels:{pillow:'PillowMC', stock:'Stock Spigot'}, values:data.pi4.startup, digits:2});
  poster({id:'storage', art:'compression', title:'World storage', metric:'Region files in MiB  ·  Lower is better',
    caption:'75,690 records  ·  Same seed and areas  ·  Two passes per setting',
    note:'All overworld region files after shutdown, including neighboring chunks and warmup.',
    labels:{pillow:'PillowMC adaptive', fixed:'PillowMC level 6'}, values:data.storage, digits:2});
}
