'use strict';
const fs = require('fs');
const os = require('os');
const path = require('path');

const EXAMPLE_CONFIG_PATH = path.join(__dirname, '..', 'config.example.json');
const DEFAULT_CONFIG = fs.readFileSync(EXAMPLE_CONFIG_PATH, 'utf8');
const DEFAULT_AGENTS_PATH = path.join(__dirname, '..', 'AGENTS.md');
const DEFAULT_AGENTS = fs.readFileSync(DEFAULT_AGENTS_PATH, 'utf8');

function resolveBothyHome() {
  const custom = (process.env.BOTHY_HOME || '').trim();
  return custom ? path.resolve(custom) : path.join(os.homedir(), '.bothy');
}

function mkdirSecure(dirPath) {
  fs.mkdirSync(dirPath, { recursive: true, mode: 0o700 });
  if (process.platform !== 'win32') {
    try { fs.chmodSync(dirPath, 0o700); } catch (_) {}
  }
}

function writeIfMissing(filePath, content) {
  if (fs.existsSync(filePath)) return false;
  fs.writeFileSync(filePath, content, { encoding: 'utf8', mode: 0o600, flag: 'wx' });
  if (process.platform !== 'win32') {
    try { fs.chmodSync(filePath, 0o600); } catch (_) {}
  }
  return true;
}

function readTextSmart(filePath) {
  const buf = fs.readFileSync(filePath);
  if (buf.length >= 3 && buf[0] === 0xef && buf[1] === 0xbb && buf[2] === 0xbf) {
    return buf.subarray(3).toString('utf8');
  }
  if (buf.length >= 2 && buf[0] === 0xff && buf[1] === 0xfe) {
    return buf.subarray(2).toString('utf16le');
  }
  if (buf.length >= 2 && buf[0] === 0xfe && buf[1] === 0xff) {
    const swapped = Buffer.allocUnsafe(buf.length - 2);
    for (let i = 2; i + 1 < buf.length; i += 2) {
      swapped[i - 2] = buf[i + 1];
      swapped[i - 1] = buf[i];
    }
    return swapped.toString('utf16le');
  }
  return buf.toString('utf8').replace(/^\uFEFF/, '');
}

function ensureBothyHome(options) {
  const refreshExample = Boolean(options && options.refreshExample);
  const home = resolveBothyHome();
  const dataDir = path.join(home, 'data');
  const runDir = path.join(home, 'run');
  const configPath = path.join(home, 'config.json');
  const examplePath = path.join(home, 'config.example.json');
  const agentsPath = path.join(home, 'AGENTS.md');
  const updateConfigPath = path.join(home, 'update.json');

  mkdirSecure(home);
  mkdirSecure(dataDir);
  mkdirSecure(runDir);

  let createdConfig = false;
  let createdAgents = false;
  try { createdConfig = writeIfMissing(configPath, DEFAULT_CONFIG); } catch (_) {}
  try { createdAgents = writeIfMissing(agentsPath, DEFAULT_AGENTS); } catch (_) {}
  try {
    if (refreshExample || !fs.existsSync(examplePath)) {
      fs.writeFileSync(examplePath, DEFAULT_CONFIG, { encoding: 'utf8', mode: 0o600 });
      if (process.platform !== 'win32') {
        try { fs.chmodSync(examplePath, 0o600); } catch (_) {}
      }
    }
  } catch (_) {}

  return {
    home,
    dataDir,
    runDir,
    configPath,
    examplePath,
    agentsPath,
    updateConfigPath,
    createdConfig,
    createdAgents,
  };
}

function readBuildMeta() {
  const pkgPath = path.join(__dirname, '..', 'package.json');
  const metaPath = path.join(__dirname, '..', 'build-meta.json');
  const pkg = JSON.parse(fs.readFileSync(pkgPath, 'utf8'));
  let meta = {};
  if (fs.existsSync(metaPath)) {
    try { meta = JSON.parse(fs.readFileSync(metaPath, 'utf8')); } catch (_) {}
  }
  return {
    name: pkg.name || '@noharry/bothy',
    version: meta.version || pkg.version || '0.1.0',
    builtAt: meta.builtAt || 'unknown',
    gitCommit: meta.gitCommit || 'unknown',
    agentRuntimeVersion: meta.agentRuntimeVersion || '1.0.0',
    workingTreeStatus: meta.workingTreeStatus || 'unknown',
  };
}

function readUpdateConfig(home) {
  const filePath = path.join(home, 'update.json');
  if (!fs.existsSync(filePath)) return {};
  try {
    const parsed = JSON.parse(readTextSmart(filePath));
    return parsed && typeof parsed === 'object' ? parsed : {};
  } catch (_) {
    return {};
  }
}

function writeUpdateConfig(home, nextCfg) {
  mkdirSecure(home);
  const filePath = path.join(home, 'update.json');
  fs.writeFileSync(filePath, JSON.stringify(nextCfg, null, 2) + '\n', { encoding: 'utf8', mode: 0o600 });
  if (process.platform !== 'win32') {
    try { fs.chmodSync(filePath, 0o600); } catch (_) {}
  }
  return filePath;
}

module.exports = {
  resolveBothyHome,
  ensureBothyHome,
  readBuildMeta,
  readUpdateConfig,
  writeUpdateConfig,
};
