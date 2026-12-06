// Phase 9: one-command check of the whole system against the running server.
//
// It plays several fake users at once and checks every rubric behaviour it can
// test from outside: register/login, both protocols, acks, delivery, duplicates,
// offline replay, encapsulation, encryption, history, multi-device, bad frames,
// dead-connection timeout and the metrics API. Each check prints PASS or FAIL.
//
// How to run (Node 22 or newer, no npm install):
//   1. Terminal 1:  cd server && ./mvnw spring-boot:run
//   2. Terminal 2 (repo root):  node tests/check-everything.js
//   Restart check (after the first run):
//      stop the server (Ctrl+C), start it again, then:
//      node tests/check-everything.js restart
//   Another machine:  node tests/check-everything.js <host:port>   e.g. 192.168.1.20:8080

const path = require('path');
const fs = require('fs');
const nacl = require(path.join(__dirname, '../server/src/main/resources/static/nacl-fast.min.js'));

const args = process.argv.slice(2);
const RESTART_MODE = args.includes('restart');
const HOST = args.find((a) => a.includes(':')) || 'localhost:8080';
const STATE_FILE = path.join(__dirname, '.check-state.json');
const PASSWORD = 'test-pass-123';

// ---------------------------------------------------------------- results
let passed = 0, failed = 0;
function check(name, ok, detail = '') {
  if (ok) { passed++; console.log(`  PASS  ${name}`); }
  else { failed++; console.log(`  FAIL  ${name}${detail ? '  -> ' + detail : ''}`); }
}
const section = (t) => console.log(`\n== ${t}`);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ---------------------------------------------------------------- HTTP
async function api(method, url, body, token) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers.Authorization = 'Bearer ' + token;
  const res = await fetch(`http://${HOST}${url}`, { method, headers, body: body ? JSON.stringify(body) : undefined });
  let json = null;
  try { json = await res.json(); } catch {}
  return { status: res.status, json };
}

// ---------------------------------------------------------------- CHATBIN v1 (same layout as BinaryProtocolCodec.java)
const enc = new TextEncoder(), dec = new TextDecoder();
function crc16(bytes) {
  let crc = 0xffff;
  for (const b of bytes) {
    crc ^= b << 8;
    for (let i = 0; i < 8; i++) crc = (crc & 0x8000) ? ((crc << 1) ^ 0x1021) & 0xffff : (crc << 1) & 0xffff;
  }
  return crc;
}
class Writer {
  constructor() { this.parts = []; }
  str(s) { const u = enc.encode(s ?? ''); const h = Buffer.alloc(2); h.writeUInt16BE(u.length); this.parts.push(h, Buffer.from(u)); }
  long(n) { const b = Buffer.alloc(8); b.writeBigInt64BE(BigInt(Math.trunc(n))); this.parts.push(b); }
  dbl(n) { const b = Buffer.alloc(8); b.writeDoubleBE(n); this.parts.push(b); }
  bytes() { return Buffer.concat(this.parts); }
}
const OPS = { login: 1, message: 2, ack: 3, users: 4, ping: 5, pong: 6, typing: 7, read: 8 };
function binEncode(p) {
  const w = new Writer();
  if (p.type === 'login') { w.str(p.from); w.long(p.lastSeen || 0); }
  else if (p.type === 'message') { w.str(p.id); w.str(p.from); w.str(p.to); w.long(p.timestamp || 0); w.long(p.seq || 0); w.str(p.body); }
  else if (p.type === 'ping') { w.long(p.ts || 0); w.dbl(-1); w.dbl(-1); }
  else if (p.type === 'typing') { w.str(p.from); w.str(p.to); }
  else if (p.type === 'read') { w.str(p.id); w.str(p.from); w.str(p.to); }
  const payload = w.bytes();
  const frame = Buffer.alloc(10 + payload.length + 2);
  frame.writeUInt16BE(0x4348, 0); frame[2] = 1; frame[3] = OPS[p.type]; frame[4] = 0; frame[5] = 0;
  frame.writeUInt32BE(payload.length, 6);
  payload.copy(frame, 10);
  frame.writeUInt16BE(crc16(frame.subarray(0, 10 + payload.length)), 10 + payload.length);
  return frame;
}
function binDecode(buf) {
  const f = Buffer.from(buf);
  if (f.readUInt16BE(0) !== 0x4348) throw new Error('bad magic');
  const len = f.readUInt32BE(6);
  if (f.length !== 12 + len) throw new Error('bad length');
  if (f.readUInt16BE(10 + len) !== crc16(f.subarray(0, 10 + len))) throw new Error('bad CRC');
  let o = 10;
  const str = () => { const n = f.readUInt16BE(o); o += 2; const s = dec.decode(f.subarray(o, o + n)); o += n; return s; };
  const long = () => { const v = Number(f.readBigInt64BE(o)); o += 8; return v; };
  const list = () => { const n = f.readUInt16BE(o); o += 2; const a = []; for (let i = 0; i < n; i++) a.push(str()); return a; };
  switch (f[3]) {
    case 2: return { type: 'message', id: str(), from: str(), to: str(), timestamp: long(), seq: long(), body: str() };
    case 3: return { type: 'ack', id: str() };
    case 4: return { type: 'users', online: list(), all: list() };
    case 6: return { type: 'pong', ts: long() };
    case 7: return { type: 'typing', from: str(), to: str() };
    case 8: return { type: 'read', id: str(), from: str(), to: str() };
    default: return { type: 'op' + f[3] };
  }
}

// ---------------------------------------------------------------- a fake client
// Keeps every packet it receives so checks can wait for a specific one.
class Client {
  constructor(name, token, binary = false) {
    this.name = name; this.token = token; this.binary = binary;
    this.inbox = []; this.waiters = []; this.closeCode = null;
  }
  open(lastSeen = 0, { login = true } = {}) {
    return new Promise((resolve, reject) => {
      const q = this.token ? `?token=${encodeURIComponent(this.token)}` : '';
      this.ws = new WebSocket(`ws://${HOST}/${this.binary ? 'ws-bin' : 'ws'}${q}`);
      this.ws.binaryType = 'arraybuffer';
      this.ws.onmessage = (ev) => {
        let p;
        try { p = this.binary ? binDecode(ev.data) : JSON.parse(ev.data); } catch (e) { p = { type: 'decode-error', error: e.message }; }
        this.inbox.push(p);
        this.waiters = this.waiters.filter((w) => !(w.test(p) && (w.resolve(p), true)));
      };
      this.ws.onclose = (ev) => { this.closeCode = ev.code; };
      this.ws.onerror = () => reject(new Error('cannot connect to ' + HOST));
      this.ws.onopen = () => {
        if (login) this.send({ type: 'login', from: this.name, lastSeen });
        resolve(this);
      };
    });
  }
  send(p) { this.ws.send(this.binary ? binEncode(p) : JSON.stringify(p)); }
  sendMsg(to, body, id = 'chk-' + Math.random().toString(36).slice(2, 10)) {
    this.send({ type: 'message', id, from: this.name, to, timestamp: Date.now(), body });
    return id;
  }
  // Resolves with the first packet (already received or future) that passes test, or null on timeout
  waitFor(test, ms = 3000) {
    const found = this.inbox.find(test);
    if (found) return Promise.resolve(found);
    return new Promise((resolve) => {
      const w = { test, resolve };
      this.waiters.push(w);
      setTimeout(() => { this.waiters = this.waiters.filter((x) => x !== w); resolve(null); }, ms);
    });
  }
  waitClose(ms) {
    return new Promise((resolve) => {
      if (this.closeCode !== null) return resolve(this.closeCode);
      const t0 = Date.now();
      const iv = setInterval(() => {
        if (this.closeCode !== null || Date.now() - t0 > ms) { clearInterval(iv); resolve(this.closeCode); }
      }, 100);
    });
  }
  messages() { return this.inbox.filter((p) => p.type === 'message'); }
  close() { try { this.ws.close(); } catch {} }
}
const isMsg = (id) => (p) => p.type === 'message' && p.id === id;
const isAck = (id) => (p) => p.type === 'ack' && p.id === id;

// ---------------------------------------------------------------- encryption (same as index.html)
const key = nacl.hash(enc.encode('check-passphrase')).slice(0, 32);
const encryptBody = (t) => {
  const nonce = nacl.randomBytes(24);
  return 'enc:' + Buffer.from(nonce).toString('base64') + ':' + Buffer.from(nacl.secretbox(enc.encode(t), nonce, key)).toString('base64');
};
const decryptBody = (b, k = key) => {
  const [, n, c] = b.split(':');
  const out = nacl.secretbox.open(new Uint8Array(Buffer.from(c, 'base64')), new Uint8Array(Buffer.from(n, 'base64')), k);
  return out ? dec.decode(out) : null;
};

const h0ok = (h) => h.status === 200 && Array.isArray(h.json?.messages);

// ================================================================ the checks
async function main() {
  console.log(`Checking server at ${HOST}${RESTART_MODE ? ' (restart mode)' : ''}`);

  section('0. Server is up and serves the web page');
  try {
    const page = await (await fetch(`http://${HOST}/`)).text();
    check('GET / returns the chat page', page.includes('id="log"') && page.includes('nacl-fast.min.js'));
    const m = await api('GET', '/api/metrics');
    check('GET /api/metrics returns JSON', m.status === 200 && typeof m.json?.activeConnections === 'number');
  } catch (e) {
    console.log(`  FAIL  cannot reach http://${HOST}  -> is the server running? (cd server && ./mvnw spring-boot:run)`);
    process.exit(1);
  }

  if (RESTART_MODE) return restartChecks();

  const tag = Date.now().toString(36).slice(-5);
  const A = 'chk_a_' + tag, B = 'chk_b_' + tag, C = 'chk_c_' + tag;

  section('1. Registration and login (Phase 6)');
  const rA = await api('POST', '/api/auth/register', { username: A, password: PASSWORD });
  const rB = await api('POST', '/api/auth/register', { username: B, password: PASSWORD });
  const rC = await api('POST', '/api/auth/register', { username: C, password: PASSWORD });
  check('register three new users -> 201 + token', [rA, rB, rC].every((r) => r.status === 201 && r.json?.token));
  check('register an existing name -> 409', (await api('POST', '/api/auth/register', { username: A, password: PASSWORD })).status === 409);
  check('login with wrong password -> 401', (await api('POST', '/api/auth/login', { username: A, password: 'wrong' })).status === 401);
  const lA = await api('POST', '/api/auth/login', { username: A, password: PASSWORD });
  check('login with right password -> 200 + token', lA.status === 200 && !!lA.json?.token);
  const tokA = rA.json.token, tokB = rB.json.token, tokC = rC.json.token;

  const intruder = await new Client(A, null).open();
  check('WebSocket login as a registered user WITHOUT token is closed (1008)', (await intruder.waitClose(3000)) === 1008);

  section('2. Protocol 1 (JSON): connect, users list, send, ack, deliver');
  const a = await new Client(A, tokA).open();
  const b = await new Client(B, tokB).open();
  const users = await a.waitFor((p) => p.type === 'users' && p.online.includes(A) && p.online.includes(B));
  check('users list shows both online', !!users);
  const id1 = a.sendMsg(B, 'hello from A');
  check('sender gets an ack', !!(await a.waitFor(isAck(id1))));
  const got1 = await b.waitFor(isMsg(id1));
  check('recipient gets the message', got1?.body === 'hello from A');
  check('server stamps the real sender and a seq number', got1?.from === A && got1?.seq > 0);

  section('3. Encapsulation: awkward text arrives byte-for-byte');
  const awkward = [
    'مرحبا بالعالم',
    'He said "hi" and {braces} [brackets] | pipe \\ backslash',
    'literal \\n and \\t (backslash-n typed as text)',
    'line one\nline two\n\ttabbed line three',
    '😀 emoji, ünïcödé, ":" colons: and enc: lookalike',
    ' leading and trailing spaces ',
    'x'.repeat(5000),
  ];
  for (const text of awkward) {
    const id = a.sendMsg(B, text);
    const m = await b.waitFor(isMsg(id));
    check(`JSON keeps: ${JSON.stringify(text).slice(0, 48)}${text.length > 40 ? '…' : ''}`, m?.body === text, m ? 'got ' + JSON.stringify(m.body).slice(0, 60) : 'not delivered');
  }

  section('4. Duplicates: the same id sent twice is delivered once');
  const dupId = a.sendMsg(B, 'only once please');
  await a.waitFor(isAck(dupId));
  a.sendMsg(B, 'only once please', dupId);
  const acks = async () => a.inbox.filter(isAck(dupId)).length;
  await sleep(800);
  check('resend is still acked (so the client stops resending)', (await acks()) === 2);
  check('recipient received it exactly once', b.messages().filter((m) => m.id === dupId).length === 1);

  section('5. Offline replay: messages sent while B is away arrive on reconnect, in order');
  const lastSeen = Math.max(...b.messages().map((m) => m.seq));
  b.close();
  await sleep(500);
  const offIds = [a.sendMsg(B, 'while you were away 1'), a.sendMsg(B, 'while you were away 2'), a.sendMsg(B, 'while you were away 3')];
  for (const id of offIds) await a.waitFor(isAck(id));
  const b2 = await new Client(B, tokB).open(lastSeen);
  const replayed = [];
  for (const id of offIds) replayed.push(await b2.waitFor(isMsg(id)));
  check('all 3 missed messages replayed', replayed.every(Boolean));
  check('replayed in seq order', replayed.every((m, i) => !i || (m && replayed[i - 1] && m.seq > replayed[i - 1].seq)));
  await sleep(300);
  check('nothing older than lastSeen replayed', b2.messages().every((m) => m.seq > lastSeen));

  section('6. Protocol 2 (CHATBIN binary) and cross-protocol delivery');
  const c = await new Client(C, tokC, true).open();
  check('binary client gets a valid users frame (magic, length, CRC ok)', !!(await c.waitFor((p) => p.type === 'users')));
  const idCA = c.sendMsg(A, 'binary -> json  مرحبا "q" {x}|\\');
  check('binary sender gets a binary ack', !!(await c.waitFor(isAck(idCA))));
  check('JSON user receives message from binary user', (await a.waitFor(isMsg(idCA)))?.body === 'binary -> json  مرحبا "q" {x}|\\');
  const idAC = a.sendMsg(C, 'json -> binary\nsecond line 😀');
  check('binary user receives message from JSON user', (await c.waitFor(isMsg(idAC)))?.body === 'json -> binary\nsecond line 😀');
  c.send({ type: 'ping', ts: 12345 });
  check('binary ping -> pong', (await c.waitFor((p) => p.type === 'pong'))?.ts === 12345);
  a.send({ type: 'ping', ts: 777 });
  check('JSON ping -> pong', (await a.waitFor((p) => p.type === 'pong' && p.ts === 777)) !== null);

  section('6b. Typing indicator (relayed live in both protocols, never stored)');
  const hBefore = (await api('GET', '/api/history', null, tokC)).json?.messages?.length;
  a.send({ type: 'typing', from: A, to: C });
  check('JSON "typing" reaches the binary user', (await c.waitFor((p) => p.type === 'typing' && p.from === A))?.to === C);
  c.send({ type: 'typing', from: C, to: A });
  check('binary "typing" reaches the JSON user', !!(await a.waitFor((p) => p.type === 'typing' && p.from === C)));
  a.send({ type: 'typing', from: B, to: C });          // A pretends to be B
  await sleep(400);
  check('server uses the real sender, so typing cannot be faked', !c.inbox.some((p) => p.type === 'typing' && p.from === B));
  const hT = await api('GET', '/api/history', null, tokC);
  check('typing signals are not saved in history', h0ok(hT) && hT.json.messages.length === hBefore);

  section('6c. Read receipts and "last seen" (extras)');
  c.send({ type: 'read', from: C, to: A, id: idAC });  // binary user C has read A's message
  check('binary "read" receipt reaches the JSON sender with the message id', (await a.waitFor((p) => p.type === 'read' && p.from === C))?.id === idAC);
  const lastUsers = [...a.inbox].reverse().find((p) => p.type === 'users');
  check('users list carries a lastSeenAt time for every user', Array.isArray(lastUsers?.lastSeenAt) && lastUsers.lastSeenAt.length === lastUsers.all.length);

  section('7. Bad input does not break the server');
  const before = (await api('GET', '/api/metrics')).json.protocolErrors;
  const broken = binEncode({ type: 'ping', ts: 1 }); broken[broken.length - 1] ^= 0xff; // corrupt the CRC
  c.ws.send(broken);
  a.ws.send('{not json at all');
  await sleep(500);
  const after = (await api('GET', '/api/metrics')).json.protocolErrors;
  check('corrupted CHATBIN frame + invalid JSON counted as protocol errors', after >= before + 2, `before ${before}, after ${after}`);
  const stillOk = c.sendMsg(A, 'still alive?');
  check('connections still work afterwards', !!(await c.waitFor(isAck(stillOk))) && !!(await a.waitFor(isMsg(stillOk))));

  section('8. End-to-end encryption (Phase 7): the server only relays ciphertext');
  const secret = 'meet at 5, room "B2" | مرحبا';
  const cipher = encryptBody(secret);
  const idE = a.sendMsg(B, cipher);
  const gotE = await b2.waitFor(isMsg(idE));
  check('recipient gets exactly the ciphertext that was sent', gotE?.body === cipher);
  check('the body on the wire does not contain the plaintext', !!gotE && !gotE.body.includes('meet at 5'));
  check('recipient with the same passphrase decrypts it', gotE && decryptBody(gotE.body) === secret);
  const wrongKey = nacl.hash(enc.encode('wrong passphrase')).slice(0, 32);
  check('a wrong passphrase cannot decrypt it', gotE && decryptBody(gotE.body, wrongKey) === null);
  console.log(`        (look at the server terminal: the line "[msg] ${A} -> ${B} | body: enc:..." shows only ciphertext)`);

  section('9. Multi-device: one user on two devices gets messages on both');
  const b3 = await new Client(B, tokB).open(1e15);
  await b3.waitFor((p) => p.type === 'users');
  const idM = a.sendMsg(B, 'to both of your devices');
  check('device 1 receives it', !!(await b2.waitFor(isMsg(idM))));
  check('device 2 receives it', !!(await b3.waitFor(isMsg(idM))));
  const idS = b2.sendMsg(A, 'sent from device 1');
  check("sender's other device gets a copy of what it sent", !!(await b3.waitFor(isMsg(idS))));

  section('10. History API (persisted in SQLite)');
  const h = await api('GET', '/api/history', null, tokB);
  const ids = new Set((h.json?.messages || []).map((m) => m.id));
  check('history for B contains the messages it received', h.status === 200 && [id1, ...offIds, idE].every((id) => ids.has(id)));
  check('history without a token -> 401', (await api('GET', '/api/history')).status === 401);

  section('11. Metrics API counts what happened');
  const m1 = (await api('GET', '/api/metrics')).json;
  check('active connections counted (>= 4 of ours)', m1.activeConnections >= 4, 'got ' + m1.activeConnections);
  check('both protocols have traffic', m1.protocols?.json?.messagesIn > 0 && m1.protocols?.binary?.messagesIn > 0);
  check('duplicate was counted', m1.totalDuplicatesIgnored >= 1);

  section('12. Dead connection is dropped within ~10 s (no heartbeat)');
  console.log('        waiting up to 20 s on a silent connection...');
  const silent = await new Client('chk_silent_' + tag, null).open();
  const t0 = Date.now();
  // keep the real clients alive with pings meanwhile
  const keepAlive = setInterval(() => { for (const x of [a, b2, b3, c]) try { x.send({ type: 'ping', ts: 1 }); } catch {} }, 3000);
  const code = await silent.waitClose(20000);
  const secs = ((Date.now() - t0) / 1000).toFixed(1);
  check(`silent connection closed by the server after ${secs} s`, code !== null && Date.now() - t0 <= 11500, 'code ' + code);
  check('active pinging clients were NOT dropped', [a, b2, b3, c].every((x) => x.closeCode === null));
  const goneName = 'chk_silent_' + tag;
  const seenUsers = await a.waitFor((p) => p.type === 'users' && p.all.includes(goneName) && !p.online.includes(goneName));
  const seenAt = seenUsers && seenUsers.lastSeenAt ? seenUsers.lastSeenAt[seenUsers.all.indexOf(goneName)] : 0;
  check('"last seen" time recorded when the dropped user went offline', seenAt > 0 && Math.abs(Date.now() - seenAt) < 15000);
  clearInterval(keepAlive);

  // remember enough to check persistence after a restart
  fs.writeFileSync(STATE_FILE, JSON.stringify({ A, B, ids: [id1, ...offIds, idE] }));
  for (const x of [a, b2, b3, c]) x.close();
  finish('Next: stop the server (Ctrl+C), start it again, then run:  node tests/check-everything.js restart');
}

async function restartChecks() {
  section('Restart: nothing accepted before the restart is lost');
  if (!fs.existsSync(STATE_FILE)) {
    console.log('  FAIL  no saved state; run the normal check first');
    process.exit(1);
  }
  const { A, B, ids } = JSON.parse(fs.readFileSync(STATE_FILE, 'utf8'));
  const lB = await api('POST', '/api/auth/login', { username: B, password: PASSWORD });
  check('account still exists after restart (login works)', lB.status === 200);
  const h = await api('GET', '/api/history', null, lB.json?.token);
  const have = new Set((h.json?.messages || []).map((m) => m.id));
  check('all messages from before the restart are in history', ids.every((id) => have.has(id)));
  const b = await new Client(B, lB.json.token).open(0);
  const replayed = await Promise.all(ids.map((id) => b.waitFor(isMsg(id))));
  check('reconnecting with lastSeen=0 replays them over the socket', replayed.every(Boolean));
  const old = await new Client(A, 'token-from-before-restart').open();
  check('an old/invalid token is rejected after restart (1008)', (await old.waitClose(3000)) === 1008);
  b.close();
  finish('');
}

function finish(next) {
  console.log(`\n${failed === 0 ? 'ALL CHECKS PASSED' : 'SOME CHECKS FAILED'}: ${passed} passed, ${failed} failed`);
  if (next && failed === 0) console.log(next);
  setTimeout(() => process.exit(failed ? 1 : 0), 200);
}

main().catch((e) => { console.error('\nCrashed:', e); process.exit(1); });
