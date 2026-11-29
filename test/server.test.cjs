'use strict';
const assert = require('node:assert/strict');
const { test } = require('node:test');
const http = require('node:http');
const net = require('node:net');
const { setTimeout: delay } = require('node:timers/promises');
const zlib = require('node:zlib');
const WebSocket = require('ws');
const { createServer } = require('../src/server');

function freePort() {
  return new Promise((resolve) => {
    const probe = net.createServer().listen(0, '127.0.0.1', () => {
      const { port } = probe.address();
      probe.close(() => resolve(port));
    });
  });
}

function request(port, options, body) {
  return new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port, agent: false, ...options }, (res) => {
      let data = '';
      res.setEncoding('utf8');
      res.on('data', (chunk) => { data += chunk; });
      res.on('end', () => resolve({ status: res.statusCode, data }));
    });
    req.on('error', reject);
    req.setTimeout(3000, () => req.destroy(new Error('request timed out')));
    req.end(body);
  });
}

test('status is served over HTTP and pushed over WebSocket (#40)', async () => {
  const port = await freePort();
  const server = await createServer({ port });
  const socket = new WebSocket(`ws://127.0.0.1:${port}/`);
  const nextMessage = () => new Promise((resolve, reject) => {
    socket.once('message', (m) => resolve(JSON.parse(m)));
    socket.once('error', reject);
  });
  try {
    assert.equal((await nextMessage()).type, 'status');
    const pushed = nextMessage();
    server.setStatus({ hr: 61 });
    assert.equal((await pushed).data.hr, 61);
    assert.equal(JSON.parse((await request(port, { path: '/api/status' })).data).hr, 61);
  } finally {
    socket.terminate();
    await server.close();
  }
});

// body-parser < 1.20.9 answered this request and then crashed the process (GHSA-27r3-jxmh-p828).
test('extra bytes after a compressed request body do not stop the server (#40)', async () => {
  const port = await freePort();
  const server = await createServer({ port });
  const switched = [];
  server.events.on('user-switch', (n) => switched.push(n));
  try {
    const body = Buffer.concat([zlib.gzipSync('{"user":2}'), Buffer.from([0]), Buffer.alloc(100 * 1024, 0x58)]);
    const reply = await request(port, {
      method: 'POST',
      path: '/api/user',
      headers: { 'content-type': 'application/json', 'content-encoding': 'gzip', 'content-length': body.length },
    }, body);
    assert.equal(reply.status, 200);
    await delay(300);
    assert.equal((await request(port, { path: '/api/status' })).status, 200);
    assert.deepEqual(switched, [2]);
  } finally {
    await server.close();
  }
});
