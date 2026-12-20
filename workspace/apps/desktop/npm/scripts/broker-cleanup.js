'use strict';
const fs = require('fs');
const path = require('path');
const { spawnSync } = require('child_process');

function delay(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function parseBrokerPid(metaContent) {
  if (typeof metaContent !== 'string') return null;
  for (const rawLine of metaContent.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line.startsWith('pid=')) continue;
    const pid = Number.parseInt(line.slice(4).trim(), 10);
    if (Number.isInteger(pid) && pid > 1) return pid;
  }
  return null;
}

function isProcessAlive(pid) {
  if (!Number.isInteger(pid) || pid <= 1) return false;
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    return Boolean(err && err.code === 'EPERM');
  }
}

async function waitForExit(pid, timeoutMs) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (!isProcessAlive(pid)) return true;
    await delay(50);
  }
  return !isProcessAlive(pid);
}

async function terminatePid(pid, options) {
  const opts = options || {};
  const platform = opts.platform || process.platform;
  const timeoutMs = opts.timeoutMs || 2000;
  if (!Number.isInteger(pid) || pid <= 1 || pid === process.pid || pid === process.ppid) {
    return false;
  }
  if (!isProcessAlive(pid)) return false;

  if (platform === 'win32') {
    const killRes = spawnSync('taskkill', ['/PID', String(pid), '/T', '/F'], { stdio: 'ignore' });
    if (killRes.error) {
      try { process.kill(pid); } catch (_) {}
    }
    await waitForExit(pid, timeoutMs);
    await delay(150);
    return !isProcessAlive(pid);
  }

  try { process.kill(pid, 'SIGTERM'); } catch (_) {}
  if (!(await waitForExit(pid, timeoutMs))) {
    try { process.kill(pid, 'SIGKILL'); } catch (_) {}
    await waitForExit(pid, 1000);
  }
  return !isProcessAlive(pid);
}

function findWindowsBrokerPids(installRoot) {
  const escapedRoot = installRoot ? installRoot.replace(/'/g, "''") : '';
  const rootMatch = escapedRoot ? ` -or $_.CommandLine -like '*${escapedRoot}*'` : '';
  const script =
    "Get-CimInstance Win32_Process -Filter \"Name='java.exe'\" | " +
    "Where-Object { $_.CommandLine -and ((" +
    "$_.CommandLine -like '*DesktopServerMainKt*' -and $_.CommandLine -like '*--broker*')" +
    `${rootMatch}) } | ForEach-Object { $_.ProcessId }`;
  try {
    const res = spawnSync(
      'powershell.exe',
      ['-NoProfile', '-NonInteractive', '-Command', script],
      { stdio: ['ignore', 'pipe', 'ignore'], encoding: 'utf8', timeout: 5000 }
    );
    if (res.status !== 0 || !res.stdout) return [];
    return res.stdout
      .split(/\r?\n/)
      .map((line) => Number.parseInt(line.trim(), 10))
      .filter((pid) => Number.isInteger(pid) && pid > 1);
  } catch (_) {
    return [];
  }
}

function cleanupStaleBrokerFiles(runDir, slug) {
  const targets = [
    path.join(runDir, `broker-${slug}.meta`),
    path.join(runDir, `broker-${slug}.endpoint`),
    path.join(runDir, `b-${slug}.sock`),
  ];
  const removed = [];
  for (const filePath of targets) {
    if (!fs.existsSync(filePath)) continue;
    try {
      fs.unlinkSync(filePath);
      removed.push(filePath);
    } catch (_) {}
  }
  return removed;
}

function readBrokerMetaEntries(runDir) {
  if (!runDir || !fs.existsSync(runDir)) return [];
  let names = [];
  try { names = fs.readdirSync(runDir); } catch (_) { return []; }
  const entries = [];
  for (const name of names) {
    if (!name.startsWith('broker-') || !name.endsWith('.meta')) continue;
    const slug = name.slice('broker-'.length, -'.meta'.length);
    const metaPath = path.join(runDir, name);
    let pid = null;
    try { pid = parseBrokerPid(fs.readFileSync(metaPath, 'utf8')); } catch (_) {}
    entries.push({ slug, pid });
  }
  return entries;
}

async function stopRunningBothyBrokers(runDir, options) {
  const opts = options || {};
  const platform = opts.platform || process.platform;
  const entries = readBrokerMetaEntries(runDir);
  const candidatePids = new Set();
  for (const entry of entries) {
    if (entry.pid) candidatePids.add(entry.pid);
  }
  if (platform === 'win32' && !opts.skipWindowsScan) {
    for (const pid of findWindowsBrokerPids(opts.installRoot || null)) {
      candidatePids.add(pid);
    }
  }
  const stoppedPids = [];
  for (const pid of candidatePids) {
    if (await terminatePid(pid, opts)) stoppedPids.push(pid);
  }
  const cleanedFiles = [];
  for (const entry of entries) {
    if (!entry.pid || !isProcessAlive(entry.pid)) {
      cleanedFiles.push(...cleanupStaleBrokerFiles(runDir, entry.slug));
    }
  }
  return { stoppedPids, cleanedFiles };
}

module.exports = {
  parseBrokerPid,
  isProcessAlive,
  terminatePid,
  findWindowsBrokerPids,
  stopRunningBothyBrokers,
};
