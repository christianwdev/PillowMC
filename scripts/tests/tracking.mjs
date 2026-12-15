import assert from 'node:assert/strict';
import { connectClient, loopbackPort, decode, varint, playPackets } from './client.mjs';
import { protocol, server, requireLine } from './harness.mjs';
import { installPlugin } from './integration.mjs';

export async function tracking(cwd, jar, count = 2, stands = 32, flags = [], joinIntervalMs = 0, probe) {
  const pkt = playPackets(protocol);
  await installPlugin(cwd, 'Tracking');
  const port = await loopbackPort();
  const clients = [];
  let done = false, target, loginTimer;
  function join(index, fail) {
    const events = new Map();
    let ready = false;
    function record(id, event) {
      events.set(id, (events.get(id) || '') + event);
    }
    const {socket, send} = connectClient({port, name:'View' + index, index, radius:6, protocol, fail, done:() => done,
      play(id, p) {
        if (id === pkt.cbPlayerPos) {
          const [tp, i] = decode(p);
          if (protocol >= 777) send(pkt.sbAcceptTp, varint(tp), p.subarray(i, i + 24), Buffer.alloc(8));
          else send(pkt.sbAcceptTp, varint(tp));
          if (!ready) send(pkt.sbPlayerLoaded);
          ready = true;
        } else if (id === pkt.cbBatchDone) {
          const quota = Buffer.alloc(4);
          quota.writeFloatBE(24);
          send(pkt.sbBatchAck, quota);
        } else if (id === pkt.cbKeepAlive) send(pkt.sbKeepAlive, p);
        else if (id === pkt.cbDisconnect) throw new Error('Disconnected ' + p.toString().slice(0,150));
        else if (id === pkt.cbAddEntity) record(decode(p)[0], '+');
        else if (id === pkt.cbRemoveEntities) {
          let [remaining, offset] = decode(p);
          while (remaining-- > 0) {
            const [entity, next] = decode(p, offset);
            record(entity, '-');
            offset = next;
          }
          assert.equal(offset, p.length);
        }
      }});
    clients.push({socket, events});
  }
  const output = await server(cwd, {jar, flat:true, flags:[...flags,
    '-Dprobe.players=' + count, '-Dprobe.stands=' + stands],
    properties:{'server-port':port, 'gamemode':'creative', 'max-players':count},
    line(text, send, reject, pid) {
      if (text.includes('Done (') && !clients.length) {
        if (joinIntervalMs) {
          // The probe starts only after all clients are online.
          join(0, reject);
          loginTimer = setInterval(() => {
            if (clients.length >= count) return clearInterval(loginTimer);
            try { join(clients.length, reject); }
            catch (error) { clearInterval(loginTimer); reject(error); }
          }, joinIntervalMs);
        } else {
          for (let i = 0; i < count; i++) join(i, reject);
        }
      }
      if (text.includes('TARGET ')) target = Number(text.split('TARGET ')[1]);
      const sample = probe && text.match(/TRACKING_SAMPLE (\d+)$/);
      if (sample) probe.sample(pid, Number(sample[1]));
      if (text.includes('TRACKING_OK ')) {
        probe?.finish(pid);
        done = true;
        send('stop');
      }
    },
    close() {
      clearInterval(loginTimer);
      for (const client of clients) client.socket.destroy();
    }
  });
  requireLine(output, /TRACKING_OK /);
  assert.equal(clients.length, count);
  clients.forEach(({events}, i) => assert.equal(events.get(target), i ? '+-' : '+-+-+-', 'spawn/remove for viewer ' + i));
  const line = output.match(/TRACKING_OK (.*)/)[1];
  console.log('  ' + line);
  return Object.fromEntries(line.split(' ').map(field => {
    const [key, value] = field.split('=');
    return [key, Number(value)];
  }));
}
