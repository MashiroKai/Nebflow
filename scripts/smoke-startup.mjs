#!/usr/bin/env node
/**
 * Cross-platform fresh-environment startup smoke gate (3-platform CI & Release Gate).
 *
 * Verifies in a completely isolated temporary home/data dir (zero pre-existing config):
 *   1. CLI / JAR artifact is present and executable via a clean `stand` shim.
 *   2. `stand version` succeeds and prints a valid version WITHOUT a leading `v` prefix.
 *   3. `stand start --home <tmp> --port <port> --no-browser` spawns the daemon cleanly
 *      (catches regressions such as macOS filewatch daemon-child crash-on-boot).
 *   4. Polling `http://127.0.0.1:<port>/api/health` returns HTTP 200 OK with healthy status.
 *   5. `stand stop --home <tmp> --port <port>` exits cleanly and the daemon process is reaped.
 *   6. On any failure, automatically prints tails of `daemon.out`, `stand.log`, and
 *      `start-attempt.log` for instant root-cause diagnosis.
 *
 * Usage:
 *   node scripts/smoke-startup.mjs --jar <path-to-assembly.jar> [--port <port>] [--timeout <sec>] [--expected-version <ver>]
 *   node scripts/smoke-startup.mjs --bin <path-to-stand-cli>    [--port <port>] [--timeout <sec>] [--expected-version <ver>]
 */

import { spawn } from 'node:child_process';
import {
  chmodSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  statSync,
  writeFileSync
} from 'node:fs';
import { createServer } from 'node:net';
import { tmpdir } from 'node:os';
import { delimiter, join, resolve } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';

const FORBIDDEN_PORTS = new Set([6138, 8080]);
const isWin = process.platform === 'win32';

function parseArgs(argv) {
  const opts = {
    jar: null,
    bin: null,
    port: null,
    timeoutSec: 60,
    expectedVersion: null,
    keepTemp: false
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--help' || a === '-h') {
      console.log(
        'Usage: node scripts/smoke-startup.mjs (--jar <jar> | --bin <cli>) [--port <port>] [--timeout <sec>] [--expected-version <ver>] [--keep-temp]'
      );
      process.exit(0);
    } else if (a === '--jar') {
      opts.jar = argv[++i];
    } else if (a === '--bin') {
      opts.bin = argv[++i];
    } else if (a === '--port') {
      opts.port = Number(argv[++i]);
    } else if (a === '--timeout') {
      opts.timeoutSec = Number(argv[++i]);
    } else if (a === '--expected-version') {
      opts.expectedVersion = argv[++i];
    } else if (a === '--keep-temp') {
      opts.keepTemp = true;
    } else {
      console.error(`smoke-startup: unknown argument: ${a}`);
      process.exit(2);
    }
  }
  if (!opts.jar && !opts.bin) {
    console.error('smoke-startup: either --jar or --bin is required');
    process.exit(2);
  }
  if (opts.jar && opts.bin) {
    console.error('smoke-startup: pass only one of --jar or --bin');
    process.exit(2);
  }
  if (!Number.isFinite(opts.timeoutSec) || opts.timeoutSec <= 0) {
    console.error(`smoke-startup: invalid --timeout: ${opts.timeoutSec}`);
    process.exit(2);
  }
  if (opts.port !== null) {
    if (!Number.isInteger(opts.port) || opts.port < 1024 || opts.port > 65535 || FORBIDDEN_PORTS.has(opts.port)) {
      console.error(`smoke-startup: forbidden or invalid --port: ${opts.port} (must be 1024..65535 and not 6138/8080)`);
      process.exit(2);
    }
  }
  return opts;
}

function allocateFreePort() {
  return new Promise((resolvePort, rejectPort) => {
    const srv = createServer();
    srv.unref();
    srv.on('error', rejectPort);
    srv.listen(0, '127.0.0.1', () => {
      const addr = srv.address();
      const port = typeof addr === 'object' && addr ? addr.port : 0;
      srv.close((err) => {
        if (err) rejectPort(err);
        else if (!port || FORBIDDEN_PORTS.has(port)) rejectPort(new Error(`allocated invalid port ${port}`));
        else resolvePort(port);
      });
    });
  });
}

function runCli(cmd, args, env, timeoutMs = 90_000) {
  return new Promise((resolveCmd) => {
    const useShell = isWin && cmd.toLowerCase().endsWith('.cmd');
    const child = spawn(cmd, args, {
      env,
      stdio: ['ignore', 'pipe', 'pipe'],
      shell: useShell,
      windowsHide: true
    });
    const outChunks = [];
    const errChunks = [];
    child.stdout.on('data', (c) => outChunks.push(c));
    child.stderr.on('data', (c) => errChunks.push(c));
    let settled = false;
    const finish = (code, timedOutFlag, errMsg) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolveCmd({
        status: timedOutFlag ? 124 : (code ?? 1),
        stdout: Buffer.concat(outChunks).toString('utf8').trim(),
        stderr: Buffer.concat(errChunks).toString('utf8').trim(),
        error: errMsg
      });
    };
    const timer = setTimeout(() => {
      try {
        child.kill('SIGKILL');
      } catch {
        // ignore
      }
      child.stdout.destroy();
      child.stderr.destroy();
      finish(124, true, `timed out after ${timeoutMs}ms`);
    }, timeoutMs);
    child.on('error', (err) => finish(1, false, err.message));
    child.on('close', (code) => finish(code, false, null));
  });
}

function isPidAlive(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return false;
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    return err && err.code === 'EPERM';
  }
}

function readPidFile(dataDir) {
  const candidates = [join(dataDir, '.pid'), join(dataDir, 'stand.pid')];
  for (const p of candidates) {
    if (existsSync(p)) {
      const raw = readFileSync(p, 'utf8').trim();
      const pid = Number(raw);
      if (Number.isInteger(pid) && pid > 0) return pid;
    }
  }
  return null;
}

function printLogTail(filePath, label, maxLines = 120) {
  if (!existsSync(filePath)) {
    console.error(`--- ${label}: (not found: ${filePath}) ---`);
    return;
  }
  const lines = readFileSync(filePath, 'utf8').split(/\r?\n/);
  const tail = lines.slice(-maxLines).join('\n');
  console.error(`--- ${label} (last ${Math.min(lines.length, maxLines)} lines) ---`);
  console.error(tail || '(empty)');
}

function dumpFailureLogs(dataDir) {
  const logsDir = join(dataDir, 'logs');
  printLogTail(join(logsDir, 'daemon.out'), 'daemon.out');
  printLogTail(join(logsDir, 'stand.log'), 'stand.log');
  printLogTail(join(logsDir, 'start-attempt.log'), 'start-attempt.log');
}

function assertValidVersion(versionOutput, expectedVersion) {
  // Expected output from `stand version`: e.g. "stand 2026.12.09-beta.3"
  const firstLine = versionOutput.split(/\r?\n/).map((l) => l.trim()).find(Boolean) || '';
  const tokens = firstLine.split(/\s+/);
  const ver = tokens[tokens.length - 1] || '';
  if (!ver) {
    throw new Error(`stand version returned empty output: ${JSON.stringify(versionOutput)}`);
  }
  if (/^[vV]/.test(ver)) {
    throw new Error(`stand version must NOT have a leading 'v' prefix, got: ${ver}`);
  }
  if (!/^\d{4}\.\d{2}\.\d{2}(-[a-zA-Z0-9.]+)?$/.test(ver) && !/^\d+\.\d+\.\d+(-[a-zA-Z0-9.]+)?$/.test(ver)) {
    throw new Error(`stand version format invalid: ${ver} (full output: ${JSON.stringify(firstLine)})`);
  }
  if (expectedVersion && ver !== expectedVersion.trim()) {
    throw new Error(`stand version mismatch: expected '${expectedVersion.trim()}', got '${ver}'`);
  }
  return ver;
}

async function pollHealth(port, timeoutSec) {
  const url = `http://127.0.0.1:${port}/api/health`;
  const deadline = Date.now() + timeoutSec * 1000;
  let lastErr = 'no attempt yet';
  while (Date.now() < deadline) {
    try {
      const res = await fetch(url, { signal: AbortSignal.timeout(3000) });
      const bodyText = await res.text();
      if (res.status === 200) {
        let parsed = null;
        try {
          parsed = JSON.parse(bodyText);
        } catch {
          throw new Error(`/api/health returned non-JSON 200 body: ${bodyText.slice(0, 200)}`);
        }
        if (parsed && (parsed.status === 'ok' || parsed.status === 'healthy' || parsed.ok === true)) {
          return parsed;
        }
        lastErr = `HTTP 200 unexpected payload: ${bodyText.slice(0, 200)}`;
      } else {
        lastErr = `HTTP ${res.status}: ${bodyText.slice(0, 200)}`;
      }
    } catch (err) {
      lastErr = err && err.message ? err.message : String(err);
    }
    await delay(500);
  }
  throw new Error(`/api/health did not become healthy within ${timeoutSec}s (last: ${lastErr})`);
}

async function waitForProcessExit(pid, port, timeoutMs = 15_000) {
  const deadline = Date.now() + timeoutMs;
  const url = `http://127.0.0.1:${port}/api/health`;
  while (Date.now() < deadline) {
    const pidAlive = pid ? isPidAlive(pid) : false;
    let portOpen = false;
    try {
      await fetch(url, { signal: AbortSignal.timeout(1000) });
      portOpen = true;
    } catch {
      portOpen = false;
    }
    if (!pidAlive && !portOpen) return;
    await delay(300);
  }
  throw new Error(`daemon still alive after stop (pid=${pid}, port=${port})`);
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  const port = opts.port ?? (await allocateFreePort());
  const tmpRoot = mkdtempSync(join(tmpdir(), 'stand-smoke-'));
  const fakeHome = join(tmpRoot, 'home');
  const dataDir = join(tmpRoot, 'stand-data');
  const binDir = join(tmpRoot, 'bin');
  mkdirSync(fakeHome, { recursive: true });
  mkdirSync(dataDir, { recursive: true });
  mkdirSync(binDir, { recursive: true });

  let cliBin;
  let cliCmd;
  let cliPrefix = [];
  if (opts.jar) {
    const absJar = resolve(opts.jar);
    if (!existsSync(absJar) || statSync(absJar).size === 0) {
      throw new Error(`JAR artifact missing or empty: ${absJar}`);
    }
    if (isWin) {
      cliBin = join(binDir, 'stand.cmd');
      writeFileSync(
        cliBin,
        `@echo off\r\njava --add-opens java.base/java.lang=ALL-UNNAMED -jar "${absJar}" %*\r\n`,
        'utf8'
      );
      cliCmd = 'java';
      cliPrefix = ['--add-opens', 'java.base/java.lang=ALL-UNNAMED', '-jar', absJar];
    } else {
      cliBin = join(binDir, 'stand');
      writeFileSync(
        cliBin,
        `#!/bin/sh\nexec java --add-opens java.base/java.lang=ALL-UNNAMED -jar "${absJar}" "$@"\n`,
        'utf8'
      );
      chmodSync(cliBin, 0o755);
      cliCmd = cliBin;
    }
  } else {
    cliBin = resolve(opts.bin);
    if (!existsSync(cliBin)) {
      throw new Error(`CLI binary not found: ${cliBin}`);
    }
    cliCmd = cliBin;
  }

  const cleanEnv = {
    ...process.env,
    HOME: fakeHome,
    USERPROFILE: fakeHome,
    STAND_HOME: dataDir,
    STAND_DATA_DIR: dataDir,
    PATH: `${binDir}${delimiter}${process.env.PATH || ''}`
  };
  delete cleanEnv.NEBFLOW_HOME;
  delete cleanEnv.NEBFLOW_PORT;
  delete cleanEnv.STAND_PORT;

  console.log(`[smoke] platform=${process.platform} arch=${process.arch} port=${port} dataDir=${dataDir}`);

  let daemonPid = null;
  try {
    // 1. Check `stand version`
    console.log('[smoke] 1/4 checking `stand version`...');
    const verRes = await runCli(cliCmd, [...cliPrefix, 'version'], cleanEnv);
    if (verRes.status !== 0) {
      throw new Error(`stand version failed (exit ${verRes.status}): ${verRes.stderr || verRes.stdout || verRes.error}`);
    }
    const ver = assertValidVersion(verRes.stdout, opts.expectedVersion);
    console.log(`[smoke] version OK: ${ver}`);

    // 2. Start daemon in fresh environment
    console.log('[smoke] 2/4 starting daemon via `stand start`...');
    const startRes = await runCli(
      cliCmd,
      [...cliPrefix, 'start', '--home', dataDir, '--port', String(port), '--no-browser'],
      cleanEnv,
      Math.max(90_000, opts.timeoutSec * 1000)
    );
    if (startRes.status !== 0) {
      throw new Error(
        `stand start failed (exit ${startRes.status}): ${startRes.stderr || startRes.stdout || startRes.error}`
      );
    }
    daemonPid = readPidFile(dataDir);
    console.log(`[smoke] daemon started (pid=${daemonPid ?? 'unknown'})`);

    // 3. Poll /api/health
    console.log(`[smoke] 3/4 polling http://127.0.0.1:${port}/api/health...`);
    const health = await pollHealth(port, opts.timeoutSec);
    console.log(`[smoke] /api/health OK: ${JSON.stringify(health)}`);

    // 4. Stop daemon and verify cleanup
    console.log('[smoke] 4/4 stopping daemon via `stand stop`...');
    const stopRes = await runCli(cliCmd, [...cliPrefix, 'stop', '--home', dataDir, '--port', String(port)], cleanEnv, isWin ? 180_000 : 60_000);
    if (stopRes.status !== 0) {
      throw new Error(
        `stand stop failed (exit ${stopRes.status}): stdout=${JSON.stringify(stopRes.stdout)} stderr=${JSON.stringify(stopRes.stderr)} err=${stopRes.error}`
      );
    }
    await waitForProcessExit(daemonPid, port, 15_000);
    daemonPid = null;
    console.log('[smoke] PASS: version -> start -> /api/health -> stop all green');
  } catch (err) {
    console.error(`[smoke] FAIL: ${err && err.message ? err.message : err}`);
    dumpFailureLogs(dataDir);
    process.exitCode = 1;
  } finally {
    if (daemonPid && isPidAlive(daemonPid)) {
      try {
        process.kill(daemonPid, 'SIGKILL');
      } catch {
        // best-effort cleanup
      }
    }
    if (!opts.keepTemp) {
      try {
        rmSync(tmpRoot, { recursive: true, force: true });
      } catch {
        // Windows file handles may linger briefly after process exit
      }
    }
  }
}

main();
