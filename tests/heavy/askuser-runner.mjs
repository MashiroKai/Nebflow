#!/usr/bin/env node
// Isolated live AskUser fixture. Never use an existing application home.
import { spawn, spawnSync } from 'node:child_process';
import { readFileSync, mkdirSync, realpathSync, existsSync } from 'node:fs';
import { createServer } from 'node:net';
import { once } from 'node:events';
import { join, resolve } from 'node:path';

const root = resolve(process.cwd());
const run = process.env.ASK_RUN_ROOT && realpathSync(process.env.ASK_RUN_ROOT);
if (!run || !run.startsWith('/private/tmp/qa-')) throw Error('existing /private/tmp/qa-* root required');
const javaHome = process.env.JAVA_HOME;
if (!javaHome) throw Error('JAVA_HOME required');
const cp = readFileSync(join(root, 'target/e2e-classpath.txt'), 'utf8').trim();
const home = join(run, 'application-home');
const privateHome = join(run, 'private-home');
if (existsSync(home)) throw Error('application home must be fresh');
mkdirSync(privateHome, { recursive: true });
const clean = { PATH: `${javaHome}/bin:/usr/bin:/bin:/usr/sbin:/sbin`, HOME: privateHome,
  JAVA_HOME: javaHome, LANG: 'en_US.UTF-8', TMPDIR: run };
const protectedPorts = [6138, 8080, 8097];
const command = (name, args) => spawnSync(name, args, { encoding: 'utf8', env: clean });
const listeners = port => {
  const r = command('/usr/sbin/lsof', ['-nP', `-iTCP:${port}`, '-sTCP:LISTEN', '-t']);
  if (r.status !== 0 && r.status !== 1) throw Error(`lsof failed: ${r.stderr}`);
  return r.stdout.trim().split(/\s+/).filter(Boolean).sort().join(',');
};
const baseline = Object.fromEntries(protectedPorts.map(p => [p, listeners(p)]));
console.log('protected listener baseline', JSON.stringify(baseline));
const pickPort = async () => {
  const s = createServer(); s.listen(0, '127.0.0.1'); await once(s, 'listening');
  const p = s.address().port; await new Promise(r => s.close(r));
  if (protectedPorts.includes(p) || listeners(p)) throw Error('port unavailable');
  return p;
};
const port = await pickPort(), mockPort = await pickPort();
if (port === mockPort) throw Error('port collision');
const env = { ...clean, NEBFLOW_HOME_DIR: home, MOCK_PORT: String(mockPort) };
// Provisioner receives only the explicitly selected fixture values, not caller environment.
const fixture = spawnSync(process.execPath, ['tests/fixtures/askuser-refresh/fixture-home.mjs', '--provision'],
  { cwd: root, env, encoding: 'utf8' });
if (fixture.status !== 0) throw Error(`fixture failed: ${fixture.stderr}`);
const configPath = join(home, 'nebflow.json');
const config = JSON.parse(readFileSync(configPath, 'utf8'));
config.plugins = { enabled: false };
config.socialChannels = { channels: {} };
// The fixture contains only a dummy loopback provider key, never production credentials.
const { writeFileSync } = await import('node:fs');
writeFileSync(configPath, JSON.stringify(config));
const children = [];
const launch = (cmd, args, childEnv, label) => {
  const child = spawn(cmd, args, { cwd: root, env: childEnv, stdio: ['ignore', 'pipe', 'pipe'] });
  let output = '';
  const exit = new Promise((resolveExit, reject) => { child.once('exit', (code, signal) => resolveExit({ code, signal })); child.once('error', reject); });
  for (const stream of [child.stdout, child.stderr]) stream.on('data', b => { output += b.toString(); });
  const entry = { child, exit, label, output: () => output }; children.push(entry); return entry;
};
const descendants = pid => {
  const r = command('/bin/ps', ['-axo', 'pid=,ppid=']);
  if (r.status !== 0) throw Error('ps failed');
  const pairs = r.stdout.trim().split('\n').map(x => x.trim().split(/\s+/).map(Number));
  const ids = new Set([pid]); let changed = true;
  while (changed) { changed = false; for (const [id, parent] of pairs) if (ids.has(parent) && !ids.has(id)) { ids.add(id); changed = true; } }
  return [...ids];
};
const audit = phase => {
  const ids = [...new Set(children.flatMap(entry => entry.child.pid && entry.child.exitCode === null && entry.child.signalCode === null ? descendants(entry.child.pid) : []))];
  for (const pid of ids) {
    const r = command('/usr/sbin/lsof', ['-nP', '-a', '-p', String(pid), '-i']);
    if (r.status !== 0 && r.status !== 1) throw Error(`audit lsof failed for ${pid}`);
    console.log(`audit ${phase} pid=${pid}\n${r.stdout}`);
    for (const line of r.stdout.split('\n').slice(1).filter(line => line.includes('(ESTABLISHED)'))) {
      const endpoints = line.match(/\s([^\s]+)->([^\s]+)\s+\(ESTABLISHED\)/);
      if (!endpoints || ![endpoints[1], endpoints[2]].every(e => /^(127\.(?:\d+\.){2}\d+|\[?::1\]?):\d+$/.test(e)))
        throw Error(`non-loopback or unparseable connection: ${line}`);
    }
  }
};
const bounded = (p, ms, label) => Promise.race([p, new Promise((_, reject) => setTimeout(() => reject(Error(`${label} timeout`)), ms).unref())]);
let gateway, mock, failed = false;
try {
  mock = launch(process.execPath, ['tests/fixtures/askuser-refresh/mock-llm.mjs', String(mockPort)], clean, 'mock');
  gateway = launch(`${javaHome}/bin/java`, [`-Duser.home=${privateHome}`, '-cp', cp, 'nebflow.Main', '--home', home,
    '--port', String(port), '--no-browser', '--foreground', 'start'],
  { ...clean, NEBFLOW_GATEWAY_PORT: String(port), NEBFLOW_GATEWAY_HOST: '127.0.0.1', STAND_GATEWAY_HOST: '127.0.0.1' }, 'gateway');
  await bounded(new Promise((resolveReady, reject) => {
    const attempt = async () => { try { if ((await fetch(`http://127.0.0.1:${port}/api/health`)).ok) return resolveReady(); } catch {} if (gateway.child.exitCode !== null) return reject(Error('gateway exited')); setTimeout(attempt, 500); }; attempt();
  }), 90000, 'readiness');
  if (listeners(port) !== String(gateway.child.pid)) throw Error('listener PID mismatch');
  for (const p of protectedPorts) if (listeners(p) !== baseline[p]) throw Error(`protected listener changed: ${p}`);
  audit('startup');
  // The token was freshly generated by this isolated engine; never inherit a host token.
  // This existing browser harness requires NEBFLOW_TOKEN; only that child receives it.
  const token = JSON.parse(readFileSync(join(home, 'auth.json'), 'utf8'));
  const test = launch(process.execPath, ['node_modules/@playwright/test/cli.js', 'test', 'tests/askuser-attach.spec.mjs', '--grep', 'live AskUser accepts'],
    { ...clean, BASE_URL: `http://127.0.0.1:${port}`, NEBFLOW_TOKEN: token, ASK_LIVE_ATTACH: '1' }, 'test');
  // Snapshot while the browser test process is alive; fail if it has already exited.
  if (test.child.exitCode !== null || test.child.signalCode !== null) throw Error('browser exited before audit');
  audit('during-test');
  const result = await bounded(test.exit, 120000, 'browser');
  console.log(`browser exit=${result.code} signal=${result.signal}`);
  if (result.code !== 0) { console.error(test.output()); failed = true; }
  audit('finish');
  for (const line of gateway.output().split('\n')) {
    if (/(relay|channel|plugin).*(fail|error|refus|denied)/i.test(line)) console.log(`integration failure: ${line}`);
  }
  if (/relay (login|connected).*success|channel.*bound successfully|plugin.*sync.*success/i.test(gateway.output())) throw Error('external integration success in log');
} catch (e) { console.error(e.message); failed = true; }
finally {
  for (const entry of [...children].reverse()) {
    const pid = entry.child.pid;
    if (!pid || entry.child.exitCode !== null || entry.child.signalCode !== null) continue;
    const ps = command('/bin/ps', ['-p', String(pid), '-o', 'command=']);
    const cwd = command('/usr/sbin/lsof', ['-a', '-p', String(pid), '-d', 'cwd', '-Fn']);
    if (ps.status !== 0 || cwd.status !== 0 || !cwd.stdout.includes(`n${root}`) || pid === 11337 || protectedPorts.some(p => listeners(p).split(',').includes(String(pid)))) {
      console.error(`refusing unsafe cleanup pid=${pid}`); failed = true; continue;
    }
    console.log(`cleanup ${entry.label} pid=${pid} command=${ps.stdout.trim()} cwd verified`);
    entry.child.kill('SIGTERM');
    try { await bounded(entry.exit, 5000, 'TERM'); }
    catch { entry.child.kill('SIGKILL'); try { await bounded(entry.exit, 5000, 'KILL'); } catch { failed = true; } }
    const alive = command('/bin/ps', ['-p', String(pid), '-o', 'pid=']);
    console.log(`cleanup pid=${pid} gone=${alive.status !== 0}`);
    if (alive.status === 0) failed = true;
  }
  for (const p of [port, mockPort]) { const result = listeners(p); console.log(`port=${p} listeners=${result || 'none'}`); if (result) failed = true; }
  for (const p of protectedPorts) if (listeners(p) !== baseline[p]) { console.error(`protected listener changed: ${p}`); failed = true; }
}
process.exitCode = failed ? 1 : 0;
