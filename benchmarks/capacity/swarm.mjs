import assert from 'node:assert/strict';
import {writeFileSync} from 'node:fs';
import {join,resolve} from 'node:path';
import {availableParallelism,cpus,platform,release} from 'node:os';
import {parseArgs} from 'node:util';
import {fileURLToPath} from 'node:url';
import {at,bin,candidate,dir,hash,prune,run,scratch,server,serverProfile,setup} from '../../scripts/tests/harness.mjs';
import {connectClient,decode,loopbackPort,varint} from '../../scripts/tests/client.mjs';
import {destination,inInitialView,reviewSwarm,scoreSwarm,swarmOrder} from './swarm-report.mjs';

const {values:args} = parseArgs({options:{calcite:{type:'string'},players:{type:'string',default:'32'},
  smoke:{type:'boolean'},'compare-pacing':{type:'boolean'},servers:{type:'string',default:'calcite,pillow'}}});
const comparePacing = !!args['compare-pacing'];
const engines = args.servers.split(',');
assert.ok(engines.every(e => ['calcite','pillow'].includes(e)) && engines.length === new Set(engines).size);
const players = Number(args.players), view = 10, steps = args.smoke ? 200 : 600;
assert.ok(Number.isSafeInteger(players) && players > 0 && players <= 100);
const exe = resolve(args.calcite ?? process.env.CALCITE_BIN ?? 'calcite');
const seed = '114862964781274189';
const rounds = args.smoke ? 1 : 3;
setup();
console.log('Output', scratch);

async function trial({engine,pacing},round) {
  const calcite = engine === 'calcite';
  const port = await loopbackPort();
  const cwd = dir(join(scratch,engine+(pacing?'-paced':'')+'-'+round));
  const clients = [], sent = new Map(), times = [], schedule = [];
  let started, login, timer, command, done = false, start, end;
  function connect(index,fail) {
    const stats = {chunks:0, batches:0, centers:[], deliveries:{}, viewMs:null, initialBatches:[]};
    let position, accept, batch = null;
    const joined = performance.now();
    stats.joinMs = joined-started;
    const seen = new Set();
    const {socket,send} = connectClient({port,name:'Walk'+index,index,radius:view,threshold:256,
      protocol:calcite ? 778 : 777, fail, done:()=>done, play(id,p) {
        // All play packets used below have shifted one slot in 26.4. Serverbound IDs are unchanged.
        if (calcite) id--;
        if (id === 73) {
          assert.equal(position,undefined,'Unexpected position correction for '+index);
          const [tp,i] = decode(p);
          position = [p.readDoubleBE(i),p.readDoubleBE(i+8),p.readDoubleBE(i+16)];
          stats.spawn = position;
          accept = () => send(0,varint(tp),p.subarray(i,i+24),Buffer.alloc(8));
        } else if (id === 45) send(28,p);
        else if (id === 32) throw Error('Disconnected '+index+' '+p.toString().slice(0,180));
        else if (id === 12) {
          assert.equal(batch,null);
          batch = 0;
        } else if (id === 46) {
          assert.notEqual(batch,null);
          batch++;
          stats.chunks++;
          if (stats.viewMs === null) {
            assert.ok(position && inInitialView(position,p.readInt32BE(),p.readInt32BE(4)), 'Unexpected initial chunk');
            seen.add(p.readBigInt64BE());
          }
        } else if (id === 11) {
          assert.equal(decode(p)[0],batch);
          const elapsed = performance.now()-joined;
          if (stats.viewMs === null) stats.initialBatches.push([batch,elapsed]);
          stats.batches++;
          batch = null;
          if (accept) { accept(); accept = null; }
          const reply = Buffer.alloc(4);
          reply.writeFloatBE(25);
          send(11,reply);
          if (stats.viewMs === null && seen.size >= 473 && position) {
            stats.viewMs = elapsed;
            stats.uniqueView = seen.size;
            send(44);
          }
        } else if (id === 96) {
          const [x,i] = decode(p);
          stats.centers.push([x,decode(p,i)[0]]);
        } else if (id === 115 && index === 0 && start && !end) {
          times.push([Number(p.readBigInt64BE()),performance.now()-start]);
        } else if ([33,66,124].includes(id)) {
          const key = p.toString().match(/walk-\d+-\d+-end/)?.[0];
          if (!key) return;
          assert.ok(sent.has(key) && !(key in stats.deliveries),'Unexpected chat delivery '+key);
          stats.deliveries[key] = performance.now()-sent.get(key);
        }
      }});
    return {stats,socket,advance(step) {
      if (!position || accept) return;
      if (step > 0) {
        const [x,y,z] = destination(position,index,step);
        const buf = Buffer.alloc(25);
        buf.writeDoubleBE(x);
        buf.writeDoubleBE(y,8);
        buf.writeDoubleBE(z,16);
        buf[24] = 1;
        send(30,buf);
        if ((step-1)%200 === (index*19)%180) {
          const key = 'walk-'+index+'-'+step+'-end';
          const data = Buffer.alloc(22);
          data.writeBigInt64BE(BigInt(Date.now()));
          sent.set(key,performance.now());
          send(9,varint(key.length),Buffer.from(key),data);
        }
      }
      send(13);
    }};
  }

  function drive(fail) {
    try {
      if (!start && clients.length === players && clients.every(c=>c.stats.viewMs !== null)) {
        start = performance.now()+2000;
        for (const c of clients) c.stats.initial = c.stats.chunks;
        console.log(engine,'all views ready');
      }
      if (start && schedule.length === steps) {
        end = performance.now();
        timer = setTimeout(()=>{done=true;command('stop');},2000);
        return;
      }
      const walk = start && performance.now() >= start;
      if (walk) schedule.push(performance.now()-start);
      for (const c of clients) c.advance(walk ? schedule.length : 0);
      const delay = walk ? Math.max(1,start+schedule.length*50-performance.now()) : 50;
      timer = setTimeout(()=>drive(fail),delay);
    } catch (e) { fail(e); }
  }
  const options = {seconds:240,line(text,send,fail) {
    if (!started && text.includes('Done (')) {
      started=performance.now();
      command=send;
      login=setInterval(()=>{
        try {
          clients.push(connect(clients.length,fail));
          if (clients.length===players) clearInterval(login);
        } catch(e) {fail(e);}
      },50);
      drive(fail);
    }
  },close(){
    clearInterval(login);
    clearTimeout(timer);
    clients.forEach(c=>c.socket.destroy());
  }};
  const properties = {'server-ip':'127.0.0.1','server-port':port,'level-seed':seed,'level-type':'minecraft:flat',
    'generate-structures':false,'generator-settings':JSON.stringify({biome:'minecraft:plains',layers:[
      {block:'minecraft:bedrock',height:1},{block:'minecraft:dirt',height:2},{block:'minecraft:grass_block',height:1}]}),
    'online-mode':false,'white-list':false,'enforce-secure-profile':false,'network-compression-threshold':256,
    'max-players':1000,'difficulty':'peaceful','allow-nether':false,'view-distance':view,'simulation-distance':view,
    'sync-chunk-writes':false,'spawn-protection':0,'pause-when-empty-seconds':-1};
  if (calcite) {
    writeFileSync(join(cwd,'server.properties'),Object.entries(properties).map(([k,v])=>k+'='+v+'\n').join(''));
    const config = {'console-dashboard':'off','record-inputs':false,heartbeat:false,...pacing};
    writeFileSync(join(cwd,'calcite.properties'),Object.entries(config).map(([k,v])=>k+'='+v+'\n').join(''));
    writeFileSync(join(cwd,'eula.txt'),'eula=true\n');
    await run(cwd,exe,['--nogui'],options);
  } else await server(cwd,{...options,properties,flags:['-Duser.home='+cwd]});
  assert.ok(done,'Server stopped before completion');
  const result = {engine,pacing,round,times,schedule,clients:clients.map(c=>c.stats)};
  writeFileSync(join(cwd,'traffic.json'),JSON.stringify(result));
  result.metrics = scoreSwarm(result,players,steps);
  console.log(engine,result.metrics);
  assert.equal(hash(calcite ? exe : candidate),report.builds[engine]);
  prune(cwd);
  return result;
}
const report = {players,view,steps,rounds,engines,seed,comparePacing,runner:hash(fileURLToPath(import.meta.url)),
  smoke:!!args.smoke,client:hash(at('scripts/tests/client.mjs')),scoring:hash(at('benchmarks/capacity/swarm-report.mjs')),
  started:new Date().toISOString(), versions:{calcite:'26.4',pillow:'26.3'},
  java:engines.includes('pillow') ? (await run(scratch,bin('java'),['-version'])).trim() : undefined,
  profile:serverProfile ? hash(serverProfile) : null,
  host:{cpu:cpus()[0].model,logical:availableParallelism(),os:platform(),release:release(),node:process.version},
  builds:Object.fromEntries(engines.map(e=>[e,hash(e==='calcite'?exe:candidate)])),trials:[]};
for(let round=1;round<=rounds;round++) for(const config of swarmOrder(engines,round,comparePacing)) {
  console.log('RUN',config.engine,config.pacing?'paced':'default',round);
  report.trials.push(await trial(config,round));
  writeFileSync(join(scratch,'swarm.json'),JSON.stringify(report)+'\n');
}
report.complete = true;
reviewSwarm(report);
writeFileSync(join(scratch,'swarm.json'),JSON.stringify(report)+'\n');
