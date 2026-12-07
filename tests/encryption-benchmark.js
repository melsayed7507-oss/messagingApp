// Phase 7/9: encrypted vs unencrypted comparison (additional feature 2)
//
// What it does:
//   Logs in two test users (A and B) over Protocol 1 (JSON on /ws), then sends
//   N messages from A to B twice: once as plain text, once encrypted exactly like
//   index.html does (TweetNaCl secretbox, key = first 32 bytes of SHA-512(passphrase)).
//   Both users live in this one program, so every time is read from ONE clock.
//
// What it measures for each mode:
//   - ack RTT:          A sends -> server acks back to A
//   - delivery latency: A sends -> B receives it (and decrypts it, in encrypted mode)
//   - crypto time:      time spent encrypting (sender) + decrypting (receiver)
//   - frame size:       bytes of the JSON frame A sends
//
// How to run (needs Node 22 or newer, no npm install):
//   1. Start the server:   cd server && ./mvnw spring-boot:run
//   2. In another terminal, from the repo root:
//        node tests/encryption-benchmark.js
//      Optional: node tests/encryption-benchmark.js <host:port> <messages> <bodyLength>
//        e.g.    node tests/encryption-benchmark.js 192.168.1.20:8080 50 200
//   Results are printed as a table and saved to tests/encryption-results.csv

const path = require('path');
const fs = require('fs');
const nacl = require(path.join(__dirname, '../server/src/main/resources/static/nacl-fast.min.js'));

const HOST = process.argv[2] || 'localhost:8080';
const N = parseInt(process.argv[3] || '50', 10);
const BODY_LEN = parseInt(process.argv[4] || '50', 10);
const PASSPHRASE = 'benchmark-passphrase';

// ---------- same encryption code as index.html ----------
const utf8 = new TextEncoder(), unutf8 = new TextDecoder();
const secretKey = nacl.hash(utf8.encode(PASSPHRASE)).slice(0, 32);
const toB64 = (bytes) => Buffer.from(bytes).toString('base64');
const fromB64 = (str) => new Uint8Array(Buffer.from(str, 'base64'));

function encryptBody(text) {
  const nonce = nacl.randomBytes(24);
  const box = nacl.secretbox(utf8.encode(text), nonce, secretKey);
  return 'enc:' + toB64(nonce) + ':' + toB64(box);
}
function decryptBody(body) {
  if (!body.startsWith('enc:')) return body;
  const parts = body.split(':');
  const out = nacl.secretbox.open(fromB64(parts[2]), fromB64(parts[1]), secretKey);
  return out ? unutf8.decode(out) : null;
}

// ---------- helpers ----------
const now = () => performance.now();
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function connect(name) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`ws://${HOST}/ws`);
    ws.onopen = () => {
      ws.send(JSON.stringify({ type: 'login', from: name, lastSeen: 0 }));
      resolve(ws);
    };
    ws.onerror = () => reject(new Error(`Could not connect to ws://${HOST}/ws (is the server running?)`));
  });
}

function stats(arr) {
  const sum = arr.reduce((a, b) => a + b, 0);
  return { avg: sum / arr.length, min: Math.min(...arr), max: Math.max(...arr) };
}

// Sends N messages from A to B in one mode, one at a time, and measures each one.
async function runMode(mode, wsA, wsB, nameA, nameB) {
  const ackRtt = [], delivery = [], crypto = [], frameBytes = [];
  let failures = 0;

  for (let i = 0; i < N; i++) {
    const text = ('msg ' + i + ' ').padEnd(BODY_LEN, 'x');
    const id = (mode === 'encrypted' ? 'enc' : 'pln') + '-' + Date.now() + '-' + i;   // same length in both modes, so only the body differs

    const t0 = now();
    const body = mode === 'encrypted' ? encryptBody(text) : text;
    const tEncrypted = now();

    const frame = JSON.stringify({ id, from: nameA, to: nameB, type: 'message', timestamp: Date.now(), body });

    const gotAck = new Promise((resolve) => {
      wsA.onmessage = (e) => { const m = JSON.parse(e.data); if (m.type === 'ack' && m.id === id) resolve(now()); };
    });
    const gotDelivery = new Promise((resolve) => {
      wsB.onmessage = (e) => {
        const m = JSON.parse(e.data);
        if (m.type === 'message' && m.id === id) {
          const tRecv = now();
          const plain = decryptBody(m.body);
          const tDone = now();
          resolve({ tDone, decryptMs: tDone - tRecv, ok: plain === text });
        }
      };
    });

    const tSend = now();
    wsA.send(frame);
    const timeout = sleep(5000).then(() => null);
    const [tAck, d] = await Promise.all([Promise.race([gotAck, timeout]), Promise.race([gotDelivery, timeout])]);
    if (tAck === null || d === null || !d.ok) { failures++; continue; }

    ackRtt.push(tAck - tSend);
    delivery.push(d.tDone - t0);                 // includes encrypt + network + server + decrypt
    crypto.push((tEncrypted - t0) + d.decryptMs);
    frameBytes.push(Buffer.byteLength(frame, 'utf8'));
    await sleep(20);                             // small gap so messages do not queue up
  }
  return { mode, ackRtt: stats(ackRtt), delivery: stats(delivery), crypto: stats(crypto), frame: stats(frameBytes), ok: ackRtt.length, failures };
}

(async () => {
  const run = Date.now();
  const nameA = 'benchA_' + run, nameB = 'benchB_' + run;   // fresh names so no old messages are replayed
  const wsA = await connect(nameA);
  const wsB = await connect(nameB);
  await sleep(500);                                         // let logins and user lists settle

  // warm-up so the first measured message is not slowed by JIT / connection setup
  await runMode('plain', wsA, wsB, nameA, nameB).catch(() => {});

  console.log(`\nServer ${HOST} | ${N} messages per mode | ${BODY_LEN}-character body | Protocol 1 (JSON)\n`);
  const results = [];
  for (const mode of ['plain', 'encrypted']) results.push(await runMode(mode, wsA, wsB, nameA, nameB));

  const f = (x) => x.toFixed(2);
  const rows = results.map((r) => ({
    mode: r.mode,
    'ack RTT avg (ms)': f(r.ackRtt.avg), 'ack RTT min/max': f(r.ackRtt.min) + ' / ' + f(r.ackRtt.max),
    'delivery avg (ms)': f(r.delivery.avg), 'delivery min/max': f(r.delivery.min) + ' / ' + f(r.delivery.max),
    'crypto avg (ms)': f(r.crypto.avg),
    'frame bytes': Math.round(r.frame.avg),
    'ok / failed': r.ok + ' / ' + r.failures,
  }));
  console.table(rows);

  const [p, e] = results;
  console.log(`Encrypted frames are ${Math.round(e.frame.avg - p.frame.avg)} bytes larger (+${f((e.frame.avg / p.frame.avg - 1) * 100)}%).`);
  console.log(`Delivery is ${f(e.delivery.avg - p.delivery.avg)} ms slower on average with encryption.\n`);

  const csv = ['mode,messages,body_chars,ack_rtt_avg_ms,ack_rtt_min_ms,ack_rtt_max_ms,delivery_avg_ms,delivery_min_ms,delivery_max_ms,crypto_avg_ms,frame_bytes_avg,failures']
    .concat(results.map((r) => [r.mode, r.ok, BODY_LEN, f(r.ackRtt.avg), f(r.ackRtt.min), f(r.ackRtt.max),
      f(r.delivery.avg), f(r.delivery.min), f(r.delivery.max), f(r.crypto.avg), Math.round(r.frame.avg), r.failures].join(',')));
  fs.writeFileSync(path.join(__dirname, 'encryption-results.csv'), csv.join('\n') + '\n');
  console.log('Saved tests/encryption-results.csv');

  wsA.close(); wsB.close();
})().catch((err) => { console.error(err.message); process.exit(1); });
