import assert from 'node:assert/strict';
import net from 'node:net';
import { deflateSync, inflateSync } from 'node:zlib';
import { once } from 'node:events';

// Default to 26.3 (777). The swarm also negotiates 26.4 (778) with Calcite.
// Callers handle version-specific play IDs. Both use negotiated zlib compression.
export function varint(n) {
  const bytes = [];
  do {
    const value = n & 127;
    n >>>= 7;
    bytes.push(value | (n ? 128 : 0));
  } while (n);
  return Buffer.from(bytes);
}

export function decode(bytes, offset = 0) {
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

export async function loopbackPort() {
  const portProbe = net.createServer().listen(0, '127.0.0.1');
  await once(portProbe, 'listening');
  const { port } = portProbe.address();
  await new Promise(resolve => portProbe.close(resolve));
  return port;
}

export function connectClient({port, name, index, radius, threshold = -1, protocol = 777, fail, done, play}) {
  assert.ok(protocol === 777 || protocol === 778);
  let state = 'login', compression = -1, offered = -1, buffer = Buffer.alloc(0);
  function send(id, ...payload) {
    let body = Buffer.concat([varint(id), ...payload]);
    if (compression >= 0) body = body.length < compression
      ? Buffer.concat([varint(0), body])
      : Buffer.concat([varint(body.length), deflateSync(body)]);
    socket.write(Buffer.concat([varint(body.length), body]));
  }

  function packet(id, p, compressed) {
    if (state === 'login') {
      if (id === 3) {
        assert.equal(offered, -1, 'Repeated Set Compression');
        const [value, end] = decode(p);
        assert.equal(end, p.length);
        assert.ok(value >= 0);
        assert.equal(value, threshold);
        offered = value;
        if (protocol === 777) compression = value;
        return;
      }
      assert.equal(offered, threshold, 'Missing compression negotiation');
      assert.equal(id, 2, 'Login failed ' + p.toString().slice(0,100));
      send(3);
      // 26.4 applies connection options after the uncompressed login acknowledgement.
      if (protocol === 778) {
        assert.equal(p.at(-1) & 2, threshold < 0 ? 0 : 2, 'Unexpected compression flag');
        compression = offered;
      }
      state = 'config';
      send(0, utf('en_us'), Buffer.from([radius,0,1,127,1,0,1,0]));
    } else if (state === 'config') {
      if (id === 15) send(7, varint(0)); // request full registry data
      if (id === 4) send(4,p);
      if (id === 3) { send(3); state = 'play'; }
      if (id === 2) throw new Error('Configuration disconnected');
    } else {
      play(id, p, compressed);
    }
  }

  const socket = net.connect(port, '127.0.0.1', () => {
    send(0, varint(protocol), utf('localhost'), Buffer.from([port >> 8,port & 255,2]));
    send(0, utf(name), Buffer.alloc(16,index + 1));
  });
  socket.on('error', fail);
  socket.on('close', () => {
    if (!done()) fail(new Error(name + ' connection closed during ' + state));
  });
  socket.on('data', data => {
    try {
      buffer = Buffer.concat([buffer, data]);
      while (!done()) {
        const [length, i] = decode(buffer);
        if (!i) return;
        assert.ok(length > 0 && length <= 2097151, 'Invalid packet length');
        if (buffer.length < i + length) return;
        let body = buffer.subarray(i, i + length);
        buffer = buffer.subarray(i + length);
        let compressed = false;
        if (compression >= 0) {
          const [size, offset] = decode(body);
          assert.ok(offset && size >= 0 && size <= 8388608);
          body = body.subarray(offset);
          if (size === 0) {
            assert.ok(body.length < compression, 'Missing packet compression');
          } else {
            assert.ok(size >= compression, 'Compressed below threshold');
            const {buffer: inflated, engine} = inflateSync(body, {info:true, maxOutputLength:size});
            assert.equal(engine.bytesWritten, body.length, 'Trailing zlib bytes');
            assert.equal(inflated.length, size);
            body = inflated;
            compressed = true;
          }
        }
        const [id, start] = decode(body);
        assert.ok(start, 'Missing packet ID');
        packet(id,body.subarray(start),compressed);
      }
    } catch (e) { fail(e); }
  });
  return {socket, send};
}
