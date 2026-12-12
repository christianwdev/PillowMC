import assert from 'node:assert/strict';
import net from 'node:net';
import { once } from 'node:events';
import { appendFileSync } from 'node:fs';
import { join } from 'node:path';
import { requireLine, server } from './harness.mjs';
import { installPlugin } from './integration.mjs';

// Minecraft Java 26.3, protocol 777. Packet IDs come from GameProtocols and
// ConfigurationProtocols. The local fixture disables compression and authentication.
function varint(n) {
  const bytes = [];
  do {
    const value = n & 127;
    n >>>= 7;
    bytes.push(value | (n ? 128 : 0));
  } while (n);
  return Buffer.from(bytes);
}

function decode(bytes, offset = 0) {
  let number = 0;
  for (let shift = 0; shift < 35; shift += 7) {
    if (offset === bytes.length) return []; // incomplete TCP frame
    const b = bytes[offset++];
    number |= (b & 127) << shift;
    if (b < 128) return [number, offset];
  }
  throw new Error('Malformed VarInt');
}

const utf = value => Buffer.concat([varint(Buffer.byteLength(value)), Buffer.from(value)]);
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

export async function flight(cwd, radius, speed, quota, multiplier = 20) {
  await installPlugin(cwd, 'ChunkSender');
  const portProbe = net.createServer().listen(0, '127.0.0.1');
  await once(portProbe, 'listening');
  const { port } = portProbe.address();
  await new Promise(resolve => portProbe.close(resolve));
  const seen = new Set();
  let socket, timer, fail, command, state = 'login', batch = null, batches = 0;
  let received = 0, forgotten = 0, tick = 0, stable = 0, moved = 0;
  let cx, cz, x, y, z, home, phase = 'spawn', turn = false, returned = false;
  let buffer = Buffer.alloc(0);
  let canMove = false;

  function send(id, ...payload) {
    const body = Buffer.concat([varint(id), ...payload]);
    socket.write(Buffer.concat([varint(body.length), body]));
  }

  function move() {
    // Collapse catch-up ticks. Never queue seconds of movement in a stalled server tick.
    if (!canMove) return;
    canMove = false;
    send(13); // CLIENT_TICK_END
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
      send(30, pos);
      moved++;
      if (moved === 96) phase = 'back';
      if (moved === 192) phase = 'settle';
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

  function packet(id, p) {
    if (state === 'login') {
      assert.equal(id, 2, 'Login failed ' + p.toString().slice(0,100));
      send(3);
      state = 'config';
      send(0, utf('en_us'), Buffer.from([radius,0,1,127,1,0,1,0]));
    } else if (state === 'config') {
      if (id === 15) send(7, varint(0)); // request full registry data
      if (id === 4) send(4,p);
      if (id === 3) { send(3); state = 'play'; }
      if (id === 2) throw new Error('Configuration disconnected');
    } else if (id === 73) {
      const [tp, i] = decode(p);
      x = p.readDoubleBE(i);
      y = p.readDoubleBE(i + 8);
      z = p.readDoubleBE(i + 16);
      send(0, varint(tp), p.subarray(i, i + 24), Buffer.alloc(8));
      if (!timer) {
        send(44);
        timer = setInterval(() => { try { move(); } catch (e) { fail(e); } }, 50);
      } else {
        assert.equal(phase, 'teleport', 'Unexpected position correction');
        assert.equal(key(x,z), '-0.5,-0.5');
        home = '-1,-1';
        phase = 'out';
      }
    } else if (id === 105) {
      canMove = true;
    } else if (id === 96) {
      const [a,i] = decode(p);
      cx = a;
      cz = decode(p,i)[0];
      if (cx <= -Math.floor(90 * speed / 16) && cz > 0) turn = true;
      if (turn && key(cx,cz) === home) returned = true;
    } else if (id === 12) {
      assert.equal(batch, null, 'Nested chunk batch');
      batch = 0;
    } else if (id === 46) {
      const px = p.readInt32BE(0), pz = p.readInt32BE(4);
      const pos = key(px, pz);
      assert.ok(inView(px - cx, pz - cz, radius), 'Stale delivery ' + pos + ' at tick ' + tick);
      assert.notEqual(batch, null, 'Chunk outside batch');
      assert.ok(!seen.has(pos), 'Duplicate chunk ' + pos + ' at tick ' + tick);
      seen.add(pos);
      received++;
      batch++;
    } else if (id === 38) {
      // Forget packets encode a packed long, reversing the x/z wire order.
      const px = p.readInt32BE(4), pz = p.readInt32BE(0);
      const pos = key(px, pz);
      assert.ok(!inView(px - cx, pz - cz, radius), 'In-view unload ' + pos + ' at tick ' + tick);
      assert.ok(seen.delete(pos), 'Unload before delivery ' + pos + ' at tick ' + tick);
      forgotten++;
    } else if (id === 11) {
      assert.equal(decode(p)[0], batch, 'Incorrect batch size');
      assert.ok(batch > 0 && batch <= (batches ? quota : 9), 'Batch exceeds client quota ' + batch);
      batches++;
      batch = null;
      const ack = Buffer.alloc(4);
      ack.writeFloatBE(quota);
      send(11,ack);
    } else if (id === 45) send(28,p);
    else if (id === 32) throw new Error('Disconnected ' + p.toString().slice(0,150));
  }

  function connect() {
    socket = net.connect(port, '127.0.0.1', () => {
      send(0, varint(777), utf('localhost'), Buffer.from([port >> 8,port & 255,2]));
      send(0, utf('FlyProbe'), Buffer.alloc(16,1));
    });
    socket.on('error', fail);
    socket.on('close', () => {
      if (phase !== 'done') fail(new Error('Connection closed during ' + phase));
    });
    socket.on('data', data => {
      try {
        buffer = Buffer.concat([buffer, data]);
        while (phase !== 'done') {
          const [length, i] = decode(buffer);
          if (!i) return;
          assert.ok(length > 0 && length <= 2097151, 'Invalid packet length');
          if (buffer.length < i + length) return;
          const body = buffer.subarray(i, i + length);
          buffer = buffer.subarray(i + length);
          const [id, start] = decode(body);
          packet(id,body.subarray(start));
        }
      } catch (e) { fail(e); }
    });
  }

  const output = await server(cwd, {
    flags:['-Dprobe.flight=true', '-Dprobe.multiplier=' + multiplier], properties:{'server-port':port, 'gamemode':'spectator',
      'view-distance':radius, 'simulation-distance':8},
    line(text, sendCommand, reject) {
      if (text.includes('Done (') && !socket) {
        fail = reject;
        command = sendCommand;
        connect();
      }
    },
    close() { clearInterval(timer); socket?.destroy(); }
  });
  assert.equal(phase, 'done', 'Never stabilized. Inspect flight.jsonl');
  requireLine(output, new RegExp('FLIGHT_SPEED_' + multiplier + 'X'));
  requireLine(output, /LATE_READY_OK /);
}
