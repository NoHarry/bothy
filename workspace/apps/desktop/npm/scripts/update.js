'use strict';
const crypto = require('crypto');
const fs = require('fs');
const https = require('https');
const os = require('os');
const path = require('path');
const zlib = require('zlib');
const { spawnSync } = require('child_process');
const { ensureBothyHome, readBuildMeta, readUpdateConfig, writeUpdateConfig } = require('./init-home');
const { stopRunningBothyBrokers } = require('./broker-cleanup');

function printHelp() {
  console.log(`Usage:
  bothy update                              Update from npm (@noharry/bothy@latest), or saved update source
  bothy update <path/to/bothy-latest.tgz>   Update directly from a local .tgz archive (remembers path)
  bothy update --from <source>              Same as positional <source>; supports npm:<pkg>, .tgz, directory, or https://
  bothy update --set-source <source>        Save default update source into ~/.bothy/update.json without installing
  bothy update --check                      Compare current version with the update source without installing
  bothy update --force                      Reinstall even if the latest version matches current version
  bothy update --no-save                    Do not overwrite ~/.bothy/update.json
`);
}

function readPackageVersionFromTgz(tgzPath) {
  try {
    const tar = zlib.gunzipSync(fs.readFileSync(tgzPath));
    let offset = 0;
    while (offset + 512 <= tar.length) {
      const header = tar.subarray(offset, offset + 512);
      if (header.every((b) => b === 0)) break;
      const name = header.subarray(0, 100).toString('utf8').replace(/\0.*$/, '');
      const prefix = header.subarray(345, 500).toString('utf8').replace(/\0.*$/, '');
      const fullName = prefix ? `${prefix}/${name}` : name;
      const sizeOctal = header.subarray(124, 136).toString('utf8').replace(/\0.*$/, '').trim();
      const size = sizeOctal ? parseInt(sizeOctal, 8) : 0;
      const dataStart = offset + 512;
      if (fullName === 'package/package.json' || fullName === './package/package.json') {
        const pkg = JSON.parse(tar.subarray(dataStart, dataStart + size).toString('utf8'));
        return typeof pkg.version === 'string' ? pkg.version.trim() : null;
      }
      offset = dataStart + Math.ceil(size / 512) * 512;
    }
  } catch (_) {}
  return null;
}

function sha256File(filePath) {
  const hash = crypto.createHash('sha256');
  hash.update(fs.readFileSync(filePath));
  return hash.digest('hex');
}

function assertSafeBasename(name, field) {
  if (typeof name !== 'string' || !name.trim() || name.includes('/') || name.includes('\\') || name.includes('..')) {
    throw new Error(`Invalid manifest ${field}: ${String(name)}`);
  }
  return name.trim();
}

function detectInstallPrefix(pkgRoot = path.resolve(__dirname, '..'), platform = process.platform) {
  const pathMod = platform === 'win32' ? path.win32 : path.posix;
  let parent = pathMod.dirname(pkgRoot);
  if (pathMod.basename(parent).startsWith('@')) parent = pathMod.dirname(parent);
  if (pathMod.basename(parent) !== 'node_modules') return null;
  const grandParent = pathMod.dirname(parent);
  if (platform !== 'win32' && pathMod.basename(grandParent) === 'lib') {
    return pathMod.dirname(grandParent);
  }
  return grandParent;
}

function resolveNpmCliJs() {
  if (process.env.npm_execpath && process.env.npm_execpath.endsWith('.js') && fs.existsSync(process.env.npm_execpath)) {
    return process.env.npm_execpath;
  }
  const nodeDir = path.dirname(process.execPath);
  const candidates = [
    path.join(nodeDir, 'node_modules', 'npm', 'bin', 'npm-cli.js'),
    path.resolve(nodeDir, '..', 'lib', 'node_modules', 'npm', 'bin', 'npm-cli.js'),
    path.resolve(nodeDir, '..', 'node_modules', 'npm', 'bin', 'npm-cli.js'),
  ];
  if (process.platform === 'win32' && process.env.APPDATA) {
    candidates.push(path.join(process.env.APPDATA, 'npm', 'node_modules', 'npm', 'bin', 'npm-cli.js'));
  }
  for (const c of candidates) {
    if (fs.existsSync(c)) return c;
  }
  return null;
}

function runNpm(args, capture) {
  const npmCli = resolveNpmCliJs();
  const stdio = capture ? ['ignore', 'pipe', 'pipe'] : 'inherit';
  if (npmCli) {
    return spawnSync(process.execPath, [npmCli, ...args], { stdio, encoding: 'utf8' });
  }
  if (process.platform !== 'win32') {
    return spawnSync('npm', args, { stdio, encoding: 'utf8' });
  }
  const winRes = spawnSync('npm.cmd', args, { stdio, encoding: 'utf8', shell: true });
  if (!winRes.error) return winRes;
  throw new Error(`Could not locate npm automatically. Run manually: npm ${args.join(' ')}`);
}

function computePrefixArgs() {
  const detected = detectInstallPrefix();
  if (!detected) return [];
  try {
    const res = runNpm(['prefix', '-g'], true);
    if (res.status === 0) {
      const defaultPrefix = path.resolve((res.stdout || '').trim());
      if (defaultPrefix.toLowerCase() === path.resolve(detected).toLowerCase()) {
        return [];
      }
    }
  } catch (_) {}
  return ['--prefix', detected];
}

function autoDetectLocalDir() {
  const candidates = [];
  const home = os.homedir();
  if (process.platform === 'win32') {
    for (let code = 68; code <= 90; code += 1) {
      const drive = `${String.fromCharCode(code)}:\\`;
      candidates.push(path.join(drive, 'My Drive', 'bothy-desktop'));
      candidates.push(path.join(drive, '我的云端硬盘', 'bothy-desktop'));
      candidates.push(path.join(drive, 'Google Drive', 'bothy-desktop'));
    }
    candidates.push(path.join(home, 'Google Drive', 'bothy-desktop'));
    candidates.push(path.join(home, 'Google Drive', 'My Drive', 'bothy-desktop'));
    candidates.push(path.join(home, 'Google Drive', '我的云端硬盘', 'bothy-desktop'));
  } else {
    candidates.push(path.join(home, 'gdrive', 'bothy-desktop'));
    candidates.push(path.join(home, 'Google Drive', 'My Drive', 'bothy-desktop'));
    candidates.push(path.join(home, 'Google Drive', 'bothy-desktop'));
    const cloudRoot = path.join(home, 'Library', 'CloudStorage');
    if (fs.existsSync(cloudRoot)) {
      try {
        for (const entry of fs.readdirSync(cloudRoot)) {
          if (entry.startsWith('GoogleDrive-')) {
            candidates.push(path.join(cloudRoot, entry, 'My Drive', 'bothy-desktop'));
            candidates.push(path.join(cloudRoot, entry, '我的云端硬盘', 'bothy-desktop'));
          }
        }
      } catch (_) {}
    }
  }
  for (const dir of candidates) {
    try {
      if (fs.existsSync(path.join(dir, 'latest.json')) || fs.existsSync(path.join(dir, 'bothy-latest.tgz'))) {
        return dir;
      }
    } catch (_) {}
  }
  return null;
}

function downloadHttps(urlString, destPath, redirectsLeft = 5) {
  return new Promise((resolve, reject) => {
    const parsed = new URL(urlString);
    if (parsed.protocol !== 'https:') {
      reject(new Error(`Refusing non-HTTPS update URL: ${urlString}`));
      return;
    }
    const req = https.get(parsed, (res) => {
      if (res.statusCode && res.statusCode >= 300 && res.statusCode < 400 && res.headers.location) {
        res.resume();
        if (redirectsLeft <= 0) {
          reject(new Error('Too many HTTPS redirects'));
          return;
        }
        const nextUrl = new URL(res.headers.location, parsed).toString();
        downloadHttps(nextUrl, destPath, redirectsLeft - 1).then(resolve, reject);
        return;
      }
      if (res.statusCode !== 200) {
        res.resume();
        reject(new Error(`HTTP ${res.statusCode} fetching ${urlString}`));
        return;
      }
      if (destPath) {
        const out = fs.createWriteStream(destPath);
        res.pipe(out);
        out.on('finish', () => out.close(() => resolve(destPath)));
        out.on('error', reject);
      } else {
        const chunks = [];
        res.on('data', (c) => chunks.push(c));
        res.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
      }
    });
    req.on('error', reject);
  });
}

function verifyManifestSha(tgzPath, expectedSha) {
  if (typeof expectedSha !== 'string' || !/^[0-9a-f]{64}$/i.test(expectedSha.trim())) {
    throw new Error('Manifest latest.json is missing a valid 64-char sha256 digest.');
  }
  const actual = sha256File(tgzPath);
  if (actual.toLowerCase() !== expectedSha.trim().toLowerCase()) {
    throw new Error(
      `SHA-256 mismatch for ${path.basename(tgzPath)} (expected ${expectedSha.trim()}, got ${actual}). ` +
      'If syncing from Google Drive, wait a few seconds for sync to finish and retry.'
    );
  }
}

function resolveNpmTarget(source, currentMeta, force, checkOnly, npmRunner = runNpm) {
  const pkgName = source.slice(4).trim();
  if (!pkgName) throw new Error('Empty npm package name after npm:');
  const hasTag = pkgName.indexOf('@', 1) > 0;
  const spec = hasTag ? pkgName : `${pkgName}@latest`;
  let latestVersion = null;
  try {
    const view = npmRunner(['view', spec, 'version'], true);
    if (view.status === 0) {
      latestVersion = (view.stdout || '').trim().split(/\r?\n/).pop() || null;
    }
  } catch (_) {}
  if (!force && latestVersion && latestVersion === currentMeta.version) {
    return { kind: 'up-to-date', latestVersion };
  }
  if (checkOnly) {
    return { kind: 'available', latestVersion: latestVersion || spec, detail: `npm registry (${spec})` };
  }
  return { kind: 'npm', spec, latestVersion };
}

async function prepareBeforeInstall(homeInfo, stopBrokers = stopRunningBothyBrokers) {
  const installRoot = path.resolve(__dirname, '..');
  const result = await stopBrokers(homeInfo.runDir, { installRoot });
  if (result.stoppedPids.length > 0) {
    console.log(`Stopped ${result.stoppedPids.length} background Bothy broker process(es) before update.`);
  }
}

async function resolveUpdateTarget(source, currentMeta, force, checkOnly, npmRunner = runNpm) {
  if (source.startsWith('npm:')) {
    return resolveNpmTarget(source, currentMeta, force, checkOnly, npmRunner);
  }

  if (source.startsWith('https://')) {
    if (source.endsWith('.json')) {
      const raw = await downloadHttps(source, null);
      const manifest = JSON.parse(raw);
      const latestVersion = String(manifest.version || '').trim();
      if (!force && latestVersion && latestVersion === currentMeta.version) {
        return { kind: 'up-to-date', latestVersion };
      }
      if (checkOnly) return { kind: 'available', latestVersion, detail: source };
      const fileName = assertSafeBasename(manifest.file || manifest.latestFile, 'file');
      const tgzUrl = new URL(fileName, source).toString();
      const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'bothy-update-'));
      const tgzPath = path.join(tmpDir, fileName);
      console.log(`Downloading ${tgzUrl} ...`);
      await downloadHttps(tgzUrl, tgzPath);
      verifyManifestSha(tgzPath, manifest.sha256);
      return { kind: 'tgz', spec: tgzPath, latestVersion, cleanupDir: tmpDir };
    }
    if (checkOnly) return { kind: 'available', latestVersion: 'remote-tgz', detail: source };
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'bothy-update-'));
    const tgzPath = path.join(tmpDir, 'bothy-update.tgz');
    console.log(`Downloading ${source} ...`);
    await downloadHttps(source, tgzPath);
    return { kind: 'tgz', spec: tgzPath, latestVersion: null, cleanupDir: tmpDir };
  }

  if (source.startsWith('http://')) {
    throw new Error(`Refusing insecure http:// update source: ${source}. Use https:// or a local path.`);
  }

  const resolvedPath = path.resolve(source);
  if (!fs.existsSync(resolvedPath)) {
    throw new Error(`Update source not found: ${resolvedPath}`);
  }
  const stat = fs.statSync(resolvedPath);
  if (stat.isDirectory()) {
    const manifestPath = path.join(resolvedPath, 'latest.json');
    if (fs.existsSync(manifestPath)) {
      const manifest = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
      const latestVersion = String(manifest.version || '').trim();
      if (!force && latestVersion && latestVersion === currentMeta.version) {
        return { kind: 'up-to-date', latestVersion };
      }
      if (checkOnly) return { kind: 'available', latestVersion, detail: resolvedPath };
      const primary = manifest.file ? path.join(resolvedPath, assertSafeBasename(manifest.file, 'file')) : null;
      const fallback = manifest.latestFile ? path.join(resolvedPath, assertSafeBasename(manifest.latestFile, 'latestFile')) : null;
      const tgzPath = (primary && fs.existsSync(primary)) ? primary : fallback;
      if (!tgzPath || !fs.existsSync(tgzPath)) {
        throw new Error(`Tarball listed in latest.json not found in ${resolvedPath}`);
      }
      verifyManifestSha(tgzPath, manifest.sha256);
      return { kind: 'tgz', spec: tgzPath, latestVersion };
    }
    const fallbackLatest = path.join(resolvedPath, 'bothy-latest.tgz');
    if (!fs.existsSync(fallbackLatest)) {
      throw new Error(`Neither latest.json nor bothy-latest.tgz found in ${resolvedPath}`);
    }
    const pkgVer = readPackageVersionFromTgz(fallbackLatest);
    if (!force && pkgVer && pkgVer === currentMeta.version) {
      return { kind: 'up-to-date', latestVersion: pkgVer };
    }
    if (checkOnly) return { kind: 'available', latestVersion: pkgVer || 'local-tgz', detail: fallbackLatest };
    return { kind: 'tgz', spec: fallbackLatest, latestVersion: pkgVer };
  }

  const pkgVer = readPackageVersionFromTgz(resolvedPath);
  if (!force && pkgVer && pkgVer === currentMeta.version) {
    return { kind: 'up-to-date', latestVersion: pkgVer };
  }
  if (checkOnly) return { kind: 'available', latestVersion: pkgVer || 'local-tgz', detail: resolvedPath };
  return { kind: 'tgz', spec: resolvedPath, latestVersion: pkgVer };
}

function parseUpdateArgs(argv) {
  const opts = { help: false, fromSource: null, setSourceOnly: null, checkOnly: false, force: false, noSave: false };
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    if (a === '--help' || a === '-h') { opts.help = true; return opts; }
    if (a === '--check') { opts.checkOnly = true; continue; }
    if (a === '--force' || a === '-f') { opts.force = true; continue; }
    if (a === '--no-save') { opts.noSave = true; continue; }
    if (a === '--from' && argv[i + 1]) { opts.fromSource = argv[++i]; continue; }
    if (a === '--set-source' && argv[i + 1]) { opts.setSourceOnly = argv[++i]; continue; }
    if (!a.startsWith('-') && !opts.fromSource) { opts.fromSource = a; continue; }
    throw new Error(`Unknown update option: ${a} (run 'bothy update --help')`);
  }
  return opts;
}

async function installUpdateTarget(target, homeInfo, stopBrokersFn, prefixArgsFn, npmRunner) {
  try {
    await prepareBeforeInstall(homeInfo, stopBrokersFn);
    const npmArgs = ['install', '-g', ...prefixArgsFn(), target.spec];
    console.log(`Running: npm ${npmArgs.join(' ')}`);
    const res = npmRunner(npmArgs, false);
    if (res.status !== 0) {
      console.error(`\nnpm exited with code ${res.status}. You can also run manually:\n  npm ${npmArgs.join(' ')}`);
      if (process.platform === 'win32') {
        console.error('Hint: close any other open Bothy terminal windows so JAR files are not locked, then retry.');
      }
      return res.status || 1;
    }
    return 0;
  } finally {
    if (target.cleanupDir) {
      try { fs.rmSync(target.cleanupDir, { recursive: true, force: true }); } catch (_) {}
    }
  }
}

async function runUpdateCli(argv, deps = {}) {
  const opts = parseUpdateArgs(argv);
  if (opts.help) { printHelp(); return 0; }
  const homeInfo = (deps.ensureBothyHome || ensureBothyHome)();
  const currentMeta = (deps.readBuildMeta || readBuildMeta)();
  const savedCfg = (deps.readUpdateConfig || readUpdateConfig)(homeInfo.home);
  const writeUpdateCfgFn = deps.writeUpdateConfig || writeUpdateConfig;
  if (opts.setSourceOnly) {
    const cfgPath = writeUpdateCfgFn(homeInfo.home, Object.assign({}, savedCfg, { source: opts.setSourceOnly }));
    console.log(`Saved default update source to ${cfgPath}: ${opts.setSourceOnly}`);
    return 0;
  }
  const envSource = ((deps.env && deps.env.BOTHY_UPDATE_SOURCE) || process.env.BOTHY_UPDATE_SOURCE || '').trim();
  const effectiveSource = opts.fromSource || envSource || savedCfg.source || `npm:${currentMeta.name || '@noharry/bothy'}`;
  console.log(`Current version : ${currentMeta.version}\nUpdate source   : ${effectiveSource}`);
  if (opts.fromSource && !opts.noSave && !opts.checkOnly) {
    writeUpdateCfgFn(homeInfo.home, Object.assign({}, savedCfg, { source: opts.fromSource }));
  }
  const npmRunner = deps.runNpm || runNpm;
  const target = await resolveUpdateTarget(effectiveSource, currentMeta, opts.force, opts.checkOnly, npmRunner);
  if (target.kind === 'up-to-date') {
    console.log(`Already up to date (${target.latestVersion}). Pass --force to reinstall.`);
    return 0;
  }
  if (target.kind === 'available') {
    console.log(`Update available: ${target.latestVersion} (from ${target.detail}). Run 'bothy update' to install.`);
    return 0;
  }
  return installUpdateTarget(
    target,
    homeInfo,
    deps.stopRunningBothyBrokers || stopRunningBothyBrokers,
    deps.computePrefixArgs || computePrefixArgs,
    npmRunner,
  );
}

module.exports = {
  runUpdateCli,
  detectInstallPrefix,
  resolveNpmTarget,
  resolveUpdateTarget,
  resolveNpmCliJs,
  readPackageVersionFromTgz,
};
