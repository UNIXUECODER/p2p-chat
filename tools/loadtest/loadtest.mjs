#!/usr/bin/env node
// Runs many headless daemons on one machine, makes them talk at once, and checks the result.
//
// Once, and again after any code change:
//   ./gradlew :node-daemon:installDist :relay-server:installDist
//   (cd client-desktop && npm ci)
// Then, from the project root:
//   node tools/loadtest/loadtest.mjs                                  small run: 3 users
//   node tools/loadtest/loadtest.mjs --users 8 --messages 20 --files 2 --chaos
//   node tools/loadtest/loadtest.mjs --relay /ip4/HOST/tcp/9100/p2p/ID   use a deployed relay
// Other options: --file-mb 5  --big-mb 200  --settle 360 (seconds)  --allow-direct
// Traffic goes through the relay unless --allow-direct is given. Exit code 1 means a check failed.

import { spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const WebSocket = createRequire(path.join(ROOT, 'client-desktop/package.json'))('ws');

const argv = process.argv.slice(2);
const option = (name, fallback) => {
  const i = argv.indexOf(`--${name}`);
  return i < 0 ? fallback : argv[i + 1];
};
const flag = (name) => argv.includes(`--${name}`);
const USERS = Number(option('users', 3));
const MESSAGES = Number(option('messages', 5));
const FILES = Number(option('files', 1));
const FILE_MB = Number(option('file-mb', 5));
const BIG_MB = Number(option('big-mb', 200));
const SETTLE_MS = Number(option('settle', 360)) * 1000;
const EXTERNAL_RELAY = option('relay', null);
const CHAOS = flag('chaos');
const JAVA = process.env.P2P_JAVA || 'java';

const RUN = fs.mkdtempSync(path.join(os.tmpdir(), 'p2p-loadtest-'));
const children = new Set();
const failures = [];
const notes = [];
const fail = (text) => { failures.push(text); console.log(`  FAIL  ${text}`); };
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

async function until(what, check, timeoutMs = 60_000, everyMs = 500) {
  const end = Date.now() + timeoutMs;
  let last;
  while (Date.now() < end) {
    try {
      const value = await check();
      if (value) return value;
    } catch (error) {
      last = error;
    }
    await sleep(everyMs);
  }
  throw new Error(`timed out waiting for ${what}${last ? `: ${last.message}` : ''}`);
}

function classpath(module) {
  const lib = path.join(ROOT, module, 'build/install', module, 'lib');
  if (!fs.existsSync(lib)) {
    throw new Error(`${lib} is missing. Run: ./gradlew :${module}:installDist`);
  }
  return path.join(lib, '*');
}

function launch(name, args) {
  const log = fs.openSync(path.join(RUN, `${name}.log`), 'a');
  const child = spawn(JAVA, args, { stdio: ['ignore', log, log] });
  fs.closeSync(log);
  children.add(child);
  child.on('error', (error) => fail(`${name} could not start: ${error.message}`));
  child.on('exit', () => children.delete(child));
  return child;
}

async function kill(child) {
  if (!child || child.exitCode !== null || child.signalCode !== null) return;
  const gone = new Promise((resolve) => child.once('exit', resolve));
  child.kill('SIGKILL'); // a crash, not a polite shutdown
  await gone;
}

// ------------------------------------------------------------------ relay

const lanAddress = () =>
  Object.values(os.networkInterfaces()).flat()
    .find((a) => a && a.family === 'IPv4' && !a.internal)?.address ?? '127.0.0.1';

const relay = { process: null, address: EXTERNAL_RELAY };

async function startRelay() {
  if (EXTERNAL_RELAY) return;
  const log = path.join(RUN, 'relay.log');
  const seen = fs.existsSync(log) ? fs.statSync(log).size : 0;
  const host = lanAddress();
  relay.process = launch('relay', ['-Xmx512m', '-cp', classpath('relay-server'), 'com.p2pchat.relay.RelayServerMain',
    '--port', '19100', '--data-dir', path.join(RUN, 'relay-data'), '--public-host', host]);
  const id = await until('the relay to start', () =>
    fs.readFileSync(log, 'utf8').slice(seen).match(/Canonical Peer ID\s*:\s*(\S+)/)?.[1]);
  relay.address = `/ip4/${host}/tcp/19100/p2p/${id}`;
}

// ------------------------------------------------------------------ one user

class User {
  constructor(index) {
    this.index = index;
    this.name = `user${index}`;
    this.dir = path.join(RUN, this.name);
    this.conversations = new Map(); // other index -> conversation id
    this.unreadable = 0;
    this.identityAlerts = 0;
    this.pending = new Map();
    this.nextId = 1;
  }

  async start() {
    const javaArgs = ['-Xmx256m'];
    if (!flag('allow-direct')) javaArgs.push('-Dp2pchat.relayOnly=true');
    this.process = launch(this.name, [...javaArgs, '-cp', classpath('node-daemon'), 'com.p2pchat.daemon.DaemonMain',
      '--data-dir', this.dir, '--rpc-port', String(19400 + this.index),
      '--listen-port', String(19300 + this.index), '--relay', relay.address]);
    this.socket = await until(`${this.name} to accept connections`, () => this.connect(), 90_000);
  }

  /** Waits until this user's daemon has (re)connected to the relay. */
  online() {
    return until(`${this.name} to reach the relay`,
      async () => (await this.rpc('network.status')).relayConnected, 90_000);
  }

  connect() {
    const token = fs.readFileSync(path.join(this.dir, 'rpc-token'), 'utf8').trim();
    return new Promise((resolve, reject) => {
      const socket = new WebSocket(`ws://127.0.0.1:${19400 + this.index}/v1?token=${token}`);
      socket.once('error', reject);
      socket.once('open', () => {
        socket.on('error', () => {});
        socket.on('message', (data) => this.receive(JSON.parse(data.toString())));
        resolve(socket);
      });
    });
  }

  receive(message) {
    if (message.method === 'event.message.unreadable') this.unreadable++;
    if (message.method === 'event.security.identityChanged') this.identityAlerts++;
    const waiting = this.pending.get(message.id);
    if (!waiting) return;
    this.pending.delete(message.id);
    if (message.error) waiting.reject(new Error(`${waiting.method}: ${message.error.message}`));
    else waiting.resolve(message.result);
  }

  rpc(method, params = {}) {
    const id = this.nextId++;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error(`${method}: no reply from ${this.name}`)), 60_000);
      const done = (settle) => (value) => { clearTimeout(timer); settle(value); };
      this.pending.set(id, { method, resolve: done(resolve), reject: done(reject) });
      this.socket.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }));
    });
  }

  async stop() {
    this.socket?.terminate();
    this.pending.clear();
    await kill(this.process);
  }

  async history(conversationId) {
    const all = [];
    let before;
    do {
      const page = await this.rpc('messages.history', { conversationId, limit: 50, ...(before && { before }) });
      all.push(...page.messages);
      before = page.nextBefore;
    } while (before);
    return all;
  }

  async transfer(conversationId, transferId) {
    const list = await this.rpc('files.list', { conversationId });
    return (Array.isArray(list) ? list : list.transfers).find((t) => t.transferId === transferId);
  }
}

// ------------------------------------------------------------------ traffic

const sent = []; // { from, to, messageId, content }
let sequence = 0;

async function send(from, to) {
  const content = `LT|${from.index}>${to.index}|${sequence++}`;
  const result = await from.rpc('messages.send', { conversationId: from.conversations.get(to.index), content });
  sent.push({ from, to, messageId: result.messageId, content });
}

const sha256 = (file) =>
  new Promise((resolve, reject) => {
    const hash = createHash('sha256');
    fs.createReadStream(file).on('data', (d) => hash.update(d)).on('end', () => resolve(hash.digest('hex')))
      .on('error', reject);
  });

function makeFile(label, megabytes) {
  const file = path.join(RUN, `${label}.bin`);
  const handle = fs.openSync(file, 'w');
  for (let i = 0; i < megabytes; i++) fs.writeSync(handle, randomBytes(1 << 20));
  fs.closeSync(handle);
  return file;
}

/** Sends a file and accepts it. `midway`, if given, runs once some but not all chunks have arrived. */
async function transferFile(from, to, label, megabytes, midway) {
  const source = makeFile(label, megabytes);
  const target = path.join(RUN, `${label}.received`);
  const fromConversation = from.conversations.get(to.index);
  const toConversation = to.conversations.get(from.index);
  try {
    const { transferId, failureReason } =
      await from.rpc('files.send', { conversationId: fromConversation, filePath: source });
    if (failureReason) throw new Error(`the offer was not sent: ${failureReason}`);
    await until('the file offer', () => to.transfer(toConversation, transferId), 120_000);
    await to.rpc('files.accept', { transferId, savePath: target });
    if (midway) {
      const state = await until('a partial download', async () => {
        const t = await to.transfer(toConversation, transferId);
        return t.chunksReceived > 0 && t;
      }, 120_000, 20);
      if (state.chunksReceived >= state.totalChunks) notes.push(`${label}: finished before it could be interrupted`);
      else await midway();
    }
    await until(`${label} to complete on both sides`, async () => {
      const receiving = await to.transfer(toConversation, transferId);
      const sending = await from.transfer(fromConversation, transferId);
      return receiving.state === 'COMPLETED' && sending.state === 'COMPLETED';
    }, SETTLE_MS, 1000);
    if ((await sha256(source)) !== (await sha256(target))) fail(`${label}: the received file differs`);
  } catch (error) {
    fail(`${label}: ${error.message}`);
  }
}

// ------------------------------------------------------------------ checks

async function missingMessages() {
  const missing = [];
  const receivedBy = new Map();
  const sentBy = new Map();
  for (const m of sent) {
    const inbox = `${m.to.index}:${m.from.index}`;
    if (!receivedBy.has(inbox)) receivedBy.set(inbox, await m.to.history(m.to.conversations.get(m.from.index)));
    const outbox = `${m.from.index}:${m.to.index}`;
    if (!sentBy.has(outbox)) sentBy.set(outbox, await m.from.history(m.from.conversations.get(m.to.index)));
    const arrived = receivedBy.get(inbox).some((r) => r.messageId === m.messageId);
    const own = sentBy.get(outbox).find((r) => r.messageId === m.messageId);
    if (!arrived || !own || !['DELIVERED', 'READ'].includes(own.state)) {
      missing.push(`${m.content} (${arrived ? 'arrived' : 'not arrived'}, sender shows ${own?.state ?? 'nothing'})`);
    }
  }
  return missing;
}

async function checkEverything(users) {
  try {
    await until('every message to be delivered', async () => (await missingMessages()).length === 0, SETTLE_MS, 3000);
  } catch {
    const missing = await missingMessages();
    fail(`${missing.length} of ${sent.length} messages not delivered, e.g. ${missing.slice(0, 5).join('; ')}`);
  }
  for (const user of users) {
    const own = new Map([...user.conversations].map(([other, id]) => [id, other]));
    const listed = await user.rpc('conversations.list');
    for (const c of Array.isArray(listed) ? listed : listed.conversations) {
      if (!own.has(c.conversationId)) fail(`${user.name} has an unexpected conversation ${c.conversationId}`);
    }
    for (const [conversationId, other] of own) {
      const seen = new Set();
      for (const m of await user.history(conversationId)) {
        const match = /^LT\|(\d+)>(\d+)\|/.exec(m.content);
        const pair = match && [Number(match[1]), Number(match[2])].sort().join('-');
        if (pair !== [user.index, other].sort().join('-')) {
          fail(`ISOLATION: ${user.name}'s chat with user${other} contains "${m.content}"`);
        }
        if (seen.has(m.content)) fail(`${user.name} has "${m.content}" twice`);
        seen.add(m.content);
      }
    }
    if (user.identityAlerts) fail(`${user.name} saw ${user.identityAlerts} unexpected "identity changed" alerts`);
    if (user.unreadable) notes.push(`${user.name} saw ${user.unreadable} "couldn't be read" notices`);
  }
}

// ------------------------------------------------------------------ run

async function main() {
  console.log(`logs and data: ${RUN}`);
  console.log('setup: relay, users, contacts');
  await startRelay();
  const users = Array.from({ length: USERS }, (_, i) => new User(i));
  for (const user of users) {
    await user.start();
    await user.rpc('identity.create', { displayName: `Load ${user.index}` });
    await user.online();
  }
  for (const user of users) {
    user.invite = (await user.rpc('identity.inviteCode')).inviteCode;
  }
  for (const user of users) {
    for (const other of users) {
      if (other === user) continue;
      const contact = await until(`${user.name} to add ${other.name}`,
        () => user.rpc('contacts.add', { inviteCode: other.invite }), 90_000, 1500);
      user.conversations.set(other.index, contact.conversationId);
    }
  }
  const pairs = users.flatMap((a) => users.filter((b) => b !== a).map((b) => [a, b]));

  console.log(`chat: ${pairs.length * MESSAGES} messages at once`);
  for (const [a, b] of pairs) await send(a, b); // open each session first
  await Promise.all(pairs.flatMap(([a, b]) => Array.from({ length: MESSAGES - 1 }, () => send(a, b))));

  console.log(`files: ${users.length * FILES} of ${FILE_MB} MB at once`);
  await Promise.all(users.flatMap((user) => Array.from({ length: FILES }, (_, n) =>
    transferFile(user, users[(user.index + 1) % USERS], `file-${user.index}-${n}`, FILE_MB))));

  if (CHAOS) {
    const [a, b] = users;
    console.log('chaos: messages to a user who has crashed');
    await b.stop();
    for (const other of users.filter((u) => u !== b)) await send(other, b);
    await b.start();
    await b.online();

    if (!EXTERNAL_RELAY) {
      console.log('chaos: messages while the relay is down');
      await kill(relay.process);
      for (const [from, to] of pairs.slice(0, 4)) await send(from, to);
      await sleep(5000);
      await startRelay();
      for (const user of users) await user.online();
    }

    console.log('chaos: receiver crashes during a large file');
    await transferFile(a, b, 'receiver-crash', BIG_MB, async () => { await b.stop(); await sleep(3000); await b.start(); await b.online(); });
    console.log('chaos: sender crashes during a large file');
    await transferFile(a, b, 'sender-crash', BIG_MB, async () => { await a.stop(); await sleep(3000); await a.start(); await a.online(); });
  }

  console.log('checking (retries can take a few minutes)');
  await checkEverything(users);
}

try {
  await main();
} catch (error) {
  fail(error.message);
} finally {
  for (const child of [...children]) await kill(child);
}
for (const note of notes) console.log(`  note  ${note}`);
console.log(failures.length
  ? `\nFAILED: ${failures.length} problem(s). Logs are in ${RUN}`
  : `\nPASSED: ${sent.length} messages between ${USERS} users${CHAOS ? ', with crashes' : ''}. Data: ${RUN}`);
process.exit(failures.length ? 1 : 0);
