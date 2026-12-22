import assert from 'node:assert/strict';
import { connectClient, loopbackPort, decode, varint, playPackets } from './client.mjs';
import { appendFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { protocol, regionDir, requireLine, server } from './harness.mjs';
import { installPlugin } from './integration.mjs';
import { verify } from './unit.mjs';

const key = (x, z) => x + ',' + z;

export function inView(dx, dz, radius) {
  dx = Math.max(0, Math.abs(dx) - 2);
  dz = Math.max(0, Math.abs(dz) - 2);
  return dx * dx + dz * dz < radius * radius;
}

// Independent oracle for ChunkTrackingView, including the outer neighbor ring.
export function view(x, z, radius) {
  const wanted = new Set();
  for (let i = -radius - 1; i <= radius + 1; i++) {
    for (let j = -radius - 1; j <= radius + 1; j++) {
      if (inView(i, j, radius)) wanted.add(key(x + i, z + j));
    }
  }
  return wanted;
}

// Spigot validates a teleport acknowledgement as movement. Before the first
// connection tick its movement baseline can still be (0, 0, 0). Wait for a
// complete tick between two VerifyChunkSender pulses before acknowledging.
export function flightClock() {
  let pending, pulses = 0;
  return {
    position(ack) {
      assert.ok(!pending, 'Position correction before acknowledgement');
      pending = ack;
      pulses = 0;
    },
    pulse(packet) {
      if (packet.readFloatBE() !== 0.5 || decode(packet, 4)[0] !== 7) return false;
      if (!pending) return true;
      if (++pulses === 2) {
        const ack = pending;
        pending = undefined;
        ack();
      }
      return false;
    }
  };
}

export async function flight(cwd, radius, speed, quota, multiplier = 20, threshold = -1, flags = []) {
  const pkt = playPackets(protocol);
  await installPlugin(cwd, 'ChunkSender');
  const port = await loopbackPort();
  const seen = new Set();
  const clock = flightClock();
  let socket, timer, fail, command, send, batch = null, batches = 0;
  let received = 0, forgotten = 0, tick = 0, stable = 0, moved = 0;
  let cx, cz, x, y, z, home, phase = 'spawn', turn = false, returned = false;
  let canMove = false;
  let compressedChunks = 0;

  function move() {
    // Collapse catch-up ticks. Never queue seconds of movement in a stalled server tick.
    if (!canMove) return;
    canMove = false;
    send(pkt.sbTickEnd); // CLIENT_TICK_END
    tick++;
    if (phase === 'spawn') {
      phase = 'teleport';
      command('tp FlyProbe -0.5 180 -0.5');
    } else if (phase === 'out' || phase === 'back') {
      const dx = phase === 'out' ? -speed : speed;
      x += dx;
      z -= dx / 2;
      const pos = Buffer.alloc(25);
      pos.writeDoubleBE(x);
      pos.writeDoubleBE(y, 8);
      pos.writeDoubleBE(z, 16);
      send(pkt.sbMovePos, pos);
      moved++;
      if (moved === 96) phase = 'turn';
      if (moved === 192) phase = 'settle';
    }

    // A slow machine may have loaded only chunks that stay visible all the way home.
    // Turn back once there is one that has to unload.
    if (phase === 'turn' && [...seen].some(k => { const [a,b] = k.split(',').map(Number); return !inView(a + 1, b + 1, radius); })) {
      phase = 'back';
    }

    if (tick % 10 !== 0 || cx === undefined) return;
    const wanted = view(cx, cz, radius);
    const missing = [...wanted].filter(k => !seen.has(k));
    const extras = [...seen].filter(k => !wanted.has(k));
    const snapshot = {tick,phase,cx,cz,received,forgotten,batches,loaded:seen.size,
      missing:missing.length,extra:extras.length,firstMissing:missing.slice(0,5)};
    appendFileSync(join(cwd,'flight.jsonl'), JSON.stringify(snapshot) + '\n');
    if (tick % 100 === 0) console.log('  ' + JSON.stringify(snapshot));
    if (phase !== 'settle' || !returned || missing.length || extras.length || batch !== null) {
      stable = 0;
      return;
    }
    if (++stable < 3) return;
    assert.equal(moved, 192);
    assert.ok(turn && forgotten > 0 && batches > 1 && received > wanted.size, 'Route did not exercise unloading');
    assert.equal(key(cx,cz), home);
    console.log('  Stable view, ' + seen.size + ' chunks, ' + received + ' arrivals, ' +
      forgotten + ' unloads, ' + batches + ' acknowledged batches');
    phase = 'done';
    clearInterval(timer);
    socket.end();
    command('stop');
  }

  function packet(id, p, compressed) {
    if (compressed && id === pkt.cbChunk) compressedChunks++;
    if (id === pkt.cbPlayerPos) {
      const [tp, i] = decode(p);
      x = p.readDoubleBE(i);
      y = p.readDoubleBE(i + 8);
      z = p.readDoubleBE(i + 16);
      canMove = false;
      if (timer) {
        assert.equal(phase, 'teleport', 'Unexpected position correction');
        assert.deepEqual([x,y,z], [-0.5,180,-0.5]);
      }
      clock.position(() => {
        if (protocol >= 777) send(pkt.sbAcceptTp, varint(tp), p.subarray(i, i + 24), Buffer.alloc(8));
        else send(pkt.sbAcceptTp, varint(tp));
        if (!timer) {
          send(pkt.sbPlayerLoaded);
          timer = setInterval(() => { try { move(); } catch (e) { fail(e); } }, 50);
        } else {
          home = '-1,-1';
          phase = 'out';
        }
      });
    } else if (id === pkt.cbSetXp && clock.pulse(p)) {
      canMove = true;
    } else if (id === pkt.cbChunkCenter) {
      const [a,i] = decode(p);
      cx = a;
      cz = decode(p,i)[0];
      if (cx <= -Math.floor(90 * speed / 16) && cz > 0) turn = true;
      if (turn && key(cx,cz) === home) returned = true;
    } else if (id === pkt.cbBatchStart) {
      assert.equal(batch, null, 'Nested chunk batch');
      batch = 0;
    } else if (id === pkt.cbChunk) {
      const px = p.readInt32BE(0), pz = p.readInt32BE(4);
      const pos = key(px, pz);
      assert.ok(inView(px - cx, pz - cz, radius), 'Stale delivery ' + pos + ' at tick ' + tick);
      assert.notEqual(batch, null, 'Chunk outside batch');
      assert.ok(!seen.has(pos), 'Duplicate chunk ' + pos + ' at tick ' + tick);
      seen.add(pos);
      received++;
      batch++;
    } else if (id === pkt.cbForgetChunk) {
      // Forget packets encode a packed long, reversing the x/z wire order.
      const px = p.readInt32BE(4), pz = p.readInt32BE(0);
      const pos = key(px, pz);
      assert.ok(!inView(px - cx, pz - cz, radius), 'In-view unload ' + pos + ' at tick ' + tick);
      assert.ok(seen.delete(pos), 'Unload before delivery ' + pos + ' at tick ' + tick);
      forgotten++;
    } else if (id === pkt.cbBatchDone) {
      assert.equal(decode(p)[0], batch, 'Incorrect batch size');
      assert.ok(batch > 0 && batch <= (batches ? quota : 9), 'Batch exceeds client quota ' + batch);
      batches++;
      batch = null;
      const ack = Buffer.alloc(4);
      ack.writeFloatBE(quota);
      send(pkt.sbBatchAck,ack);
    } else if (id === pkt.cbKeepAlive) send(pkt.sbKeepAlive,p);
    else if (id === pkt.cbDisconnect) throw new Error('Disconnected ' + p.toString().slice(0,150));
  }

  const output = await server(cwd, {
    flags:['-Dprobe.flight=true', '-Dprobe.multiplier=' + multiplier, ...flags], properties:{'server-port':port, 'gamemode':'spectator',
      'network-compression-threshold':threshold,
      'view-distance':radius, 'simulation-distance':8},
    line(text, sendCommand, reject) {
      if (text.includes('Done (') && !socket) {
        fail = reject;
        command = sendCommand;
        ({socket, send} = connectClient({port, name:'FlyProbe', index:0, radius, threshold, protocol, fail,
          done:() => phase === 'done', play:packet}));
      }
    },
    close() { clearInterval(timer); socket?.destroy(); }
  });
  assert.equal(phase, 'done', 'Never stabilized. Inspect flight.jsonl');
  assert.doesNotMatch(output, /FlyProbe moved too quickly!/);
  if (threshold >= 0) assert.equal(compressedChunks, received, 'Expected all chunk packets to be compressed');
  requireLine(output, new RegExp('FLIGHT_SPEED_' + multiplier + 'X'));
  requireLine(output, /LATE_READY_OK /);
  const positions = join(cwd, 'view.txt');
  writeFileSync(positions, [...seen].join('\n') + '\n');
  await verify(cwd, 'Pregen', new RegExp('Verified ' + seen.size + ' FULL chunks after flight'),
    [regionDir(cwd), '--view', positions]);
}
