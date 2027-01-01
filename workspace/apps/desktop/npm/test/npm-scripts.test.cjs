'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const zlib = require('node:zlib');
const { spawn } = require('node:child_process');

const {
  parseBrokerPid,
  isProcessAlive,
  stopRunningBothyBrokers,
} = require('../scripts/broker-cleanup');
const {
  detectInstallPrefix,
  readPackageVersionFromTgz,
  resolveNpmTarget,
  runUpdateCli,
} = require('../scripts/update');
const { readUpdateConfig, writeUpdateConfig } = require('../scripts/init-home');
const { resolveJava } = require('../scripts/java-runtime');

function makeTempDir(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

test('parseBrokerPid parses valid broker meta and rejects invalid pids', () => {
  assert.equal(parseBrokerPid('pid=4242\nbuild=abcd1234\n'), 4242);
  assert.equal(parseBrokerPid('build=abcd1234\npid= 9001 \r\n'), 9001);
  assert.equal(parseBrokerPid('pid=1\nbuild=abc\n'), null);
  assert.equal(parseBrokerPid('pid=0\n'), null);
  assert.equal(parseBrokerPid('pid=notanumber\n'), null);
  assert.equal(parseBrokerPid(''), null);
});

test('stopRunningBothyBrokers stops live broker process and cleans stale metadata only', async () => {
  const runDir = makeTempDir('bothy-broker-test-');
  const child = spawn(process.execPath, ['-e', 'setInterval(() => {}, 10000);'], { stdio: 'ignore' });
  const slug = 'deadbeef1234';
  const metaPath = path.join(runDir, `broker-${slug}.meta`);
  const endpointPath = path.join(runDir, `broker-${slug}.endpoint`);
  const sockPath = path.join(runDir, `b-${slug}.sock`);
  const logPath = path.join(runDir, `broker-${slug}.log`);
  try {
    assert.ok(child.pid && isProcessAlive(child.pid));
    fs.writeFileSync(metaPath, `pid=${child.pid}\nbuild=feedface\n`, 'utf8');
    fs.writeFileSync(endpointPath, 'port=12345\ntoken=abcdef\n', 'utf8');
    fs.writeFileSync(sockPath, '', 'utf8');
    fs.writeFileSync(logPath, 'broker startup log\n', 'utf8');

    const res = await stopRunningBothyBrokers(runDir, { skipWindowsScan: true, timeoutMs: 2000 });
    assert.deepEqual(res.stoppedPids, [child.pid]);
    assert.equal(isProcessAlive(child.pid), false);
    assert.equal(fs.existsSync(metaPath), false);
    assert.equal(fs.existsSync(endpointPath), false);
    assert.equal(fs.existsSync(sockPath), false);
    assert.equal(fs.existsSync(logPath), true);
  } finally {
    try { child.kill('SIGKILL'); } catch (_) {}
    fs.rmSync(runDir, { recursive: true, force: true });
  }
});

test('stopRunningBothyBrokers refuses to kill self pid and cleans dead stale pids', async () => {
  const runDir = makeTempDir('bothy-broker-self-');
  try {
    const selfMeta = path.join(runDir, 'broker-self.meta');
    const deadMeta = path.join(runDir, 'broker-dead.meta');
    const deadEndpoint = path.join(runDir, 'broker-dead.endpoint');
    fs.writeFileSync(selfMeta, `pid=${process.pid}\nbuild=self\n`, 'utf8');
    fs.writeFileSync(deadMeta, 'pid=99999999\nbuild=old\n', 'utf8');
    fs.writeFileSync(deadEndpoint, 'port=1\ntoken=x\n', 'utf8');

    const res = await stopRunningBothyBrokers(runDir, { skipWindowsScan: true });
    assert.deepEqual(res.stoppedPids, []);
    assert.equal(fs.existsSync(selfMeta), true);
    assert.equal(fs.existsSync(deadMeta), false);
    assert.equal(fs.existsSync(deadEndpoint), false);
  } finally {
    fs.rmSync(runDir, { recursive: true, force: true });
  }
});

test('detectInstallPrefix resolves scoped packages across macOS, Linux, Windows, and dev checkout', () => {
  assert.equal(
    detectInstallPrefix('/opt/homebrew/lib/node_modules/@noharry/bothy', 'darwin'),
    '/opt/homebrew'
  );
  assert.equal(
    detectInstallPrefix('/usr/local/lib/node_modules/@noharry/bothy', 'linux'),
    '/usr/local'
  );
  assert.equal(
    detectInstallPrefix('C:\\Users\\alice\\AppData\\Roaming\\npm\\node_modules\\@noharry\\bothy', 'win32'),
    'C:\\Users\\alice\\AppData\\Roaming\\npm'
  );
  assert.equal(
    detectInstallPrefix('/repo/workspace/apps/desktop/npm', 'darwin'),
    null
  );
});

test('resolveNpmTarget handles scoped packages, explicit versions, up-to-date, and force', () => {
  const stubRunner = (args) => {
    assert.equal(args[0], 'view');
    return { status: 0, stdout: '0.6.0\n' };
  };
  assert.deepEqual(
    resolveNpmTarget('npm:@noharry/bothy', { version: '0.6.0' }, false, false, stubRunner),
    { kind: 'up-to-date', latestVersion: '0.6.0' }
  );
  assert.deepEqual(
    resolveNpmTarget('npm:@noharry/bothy', { version: '0.6.0' }, true, false, stubRunner),
    { kind: 'npm', spec: '@noharry/bothy@latest', latestVersion: '0.6.0' }
  );
  assert.deepEqual(
    resolveNpmTarget('npm:@noharry/bothy', { version: '0.2.0' }, false, true, stubRunner),
    { kind: 'available', latestVersion: '0.6.0', detail: 'npm registry (@noharry/bothy@latest)' }
  );
  assert.deepEqual(
    resolveNpmTarget('npm:@noharry/bothy@0.6.0', { version: '0.2.0' }, false, false, stubRunner),
    { kind: 'npm', spec: '@noharry/bothy@0.6.0', latestVersion: '0.6.0' }
  );
});

test('resolveJava respects BOTHY_JAVA_BIN override before JAVA_HOME or PATH', () => {
  const tmpDir = makeTempDir('bothy-java-test-');
  const fakeJava = path.join(tmpDir, process.platform === 'win32' ? 'java.exe' : 'java');
  const prevOverride = process.env.BOTHY_JAVA_BIN;
  const prevJavaHome = process.env.JAVA_HOME;
  try {
    fs.writeFileSync(fakeJava, '', 'utf8');
    process.env.BOTHY_JAVA_BIN = fakeJava;
    const info = resolveJava();
    assert.equal(info.source, 'override');
    assert.equal(info.executable, fakeJava);
  } finally {
    if (prevOverride === undefined) delete process.env.BOTHY_JAVA_BIN;
    else process.env.BOTHY_JAVA_BIN = prevOverride;
    if (prevJavaHome === undefined) delete process.env.JAVA_HOME;
    else process.env.JAVA_HOME = prevJavaHome;
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

function buildFakeTgz(files) {
  const blocks = [];
  for (const [name, content] of Object.entries(files)) {
    const data = Buffer.from(content, 'utf8');
    const hdr = Buffer.alloc(512, 0);
    hdr.write(name, 0, Math.min(name.length, 100), 'utf8');
    hdr.write('0000644\0', 100, 8, 'ascii');
    hdr.write('0000000\0', 108, 8, 'ascii');
    hdr.write('0000000\0', 116, 8, 'ascii');
    hdr.write(`${data.length.toString(8).padStart(11, '0')}\0`, 124, 12, 'ascii');
    hdr.write('00000000000\0', 136, 12, 'ascii');
    hdr.fill(0x20, 148, 156);
    hdr.write('0', 156, 1, 'ascii');
    let sum = 0;
    for (let i = 0; i < 512; i += 1) sum += hdr[i];
    hdr.write(`${sum.toString(8).padStart(6, '0')}\0 `, 148, 8, 'ascii');
    blocks.push(hdr, data);
    const pad = (512 - (data.length % 512)) % 512;
    if (pad > 0) blocks.push(Buffer.alloc(pad, 0));
  }
  blocks.push(Buffer.alloc(1024, 0));
  return zlib.gzipSync(Buffer.concat(blocks));
}

function makeFakeUpdateHarness(initialVersion, distTags) {
  const home = makeTempDir('bothy-upgrade-home-');
  const runDir = path.join(home, 'run');
  fs.mkdirSync(runDir, { recursive: true });
  let currentVersion = initialVersion;
  const calls = [];
  let brokersStoppedCount = 0;
  const deps = {
    ensureBothyHome: () => ({ home, runDir }),
    readBuildMeta: () => ({ name: '@noharry/bothy', version: currentVersion }),
    readUpdateConfig,
    writeUpdateConfig,
    computePrefixArgs: () => ['--prefix', '/tmp/fake-npm-prefix'],
    stopRunningBothyBrokers: async (dir) => {
      assert.equal(dir, runDir);
      brokersStoppedCount += 1;
      return { stoppedPids: [12345] };
    },
    runNpm: (args) => {
      calls.push(args);
      if (args[0] === 'view') {
        const spec = args[1];
        const tag = spec.includes('@beta') ? 'beta' : 'latest';
        return { status: 0, stdout: `${distTags[tag]}\n` };
      }
      if (args[0] === 'install') {
        const spec = args[args.length - 1];
        if (spec.endsWith('@beta')) currentVersion = distTags.beta;
        else if (spec.endsWith('@latest')) currentVersion = distTags.latest;
        else if (spec.endsWith('.tgz')) currentVersion = readPackageVersionFromTgz(spec) || currentVersion;
        return { status: 0, stdout: '', stderr: '' };
      }
      return { status: 1, stdout: '', stderr: `unexpected npm args: ${args.join(' ')}` };
    },
  };
  return {
    home,
    deps,
    calls,
    getVersion: () => currentVersion,
    getBrokersStoppedCount: () => brokersStoppedCount,
    cleanup: () => fs.rmSync(home, { recursive: true, force: true }),
  };
}

test('upgrade flow: stable default stays on @latest, explicit @beta upgrades and persists channel, and switches back cleanly', async () => {
  const tags = { latest: '1.0.2', beta: '1.1.0-beta.1' };
  const h = makeFakeUpdateHarness('1.0.2', tags);
  try {
    // 1. Default `bothy update` on stable 1.0.2 stays on @latest and never pulls @beta.
    assert.equal(await runUpdateCli([], h.deps), 0);
    assert.equal(h.getVersion(), '1.0.2');
    assert.equal(h.getBrokersStoppedCount(), 0);

    // 2. `--check` on @beta is read-only: does not install and does not mutate ~/.bothy/update.json.
    assert.equal(await runUpdateCli(['--check', 'npm:@noharry/bothy@beta'], h.deps), 0);
    assert.equal(h.getVersion(), '1.0.2');
    assert.equal(readUpdateConfig(h.home).source, undefined);

    // 3. Explicit upgrade to @beta stops brokers, installs 1.1.0-beta.1, and saves @beta channel.
    assert.equal(await runUpdateCli(['npm:@noharry/bothy@beta'], h.deps), 0);
    assert.equal(h.getVersion(), '1.1.0-beta.1');
    assert.equal(h.getBrokersStoppedCount(), 1);
    assert.equal(readUpdateConfig(h.home).source, 'npm:@noharry/bothy@beta');

    // 4. Subsequent `bothy update` tracks saved @beta channel: up-to-date on beta.1, then upgrades to beta.2.
    assert.equal(await runUpdateCli([], h.deps), 0);
    assert.equal(h.getBrokersStoppedCount(), 1);
    tags.beta = '1.1.0-beta.2';
    assert.equal(await runUpdateCli([], h.deps), 0);
    assert.equal(h.getVersion(), '1.1.0-beta.2');
    assert.equal(h.getBrokersStoppedCount(), 2);

    // 5. `--no-save` switches back to @latest without overwriting saved source, then saved switch persists @latest.
    assert.equal(await runUpdateCli(['--no-save', 'npm:@noharry/bothy@latest'], h.deps), 0);
    assert.equal(h.getVersion(), '1.0.2');
    assert.equal(readUpdateConfig(h.home).source, 'npm:@noharry/bothy@beta');
    assert.equal(await runUpdateCli(['npm:@noharry/bothy@latest', '--force'], h.deps), 0);
    assert.equal(readUpdateConfig(h.home).source, 'npm:@noharry/bothy@latest');
  } finally {
    h.cleanup();
  }
});

test('upgrade flow: local beta .tgz and manifest directory enforce sha256 and upgrade from stable 1.0.2', async () => {
  const h = makeFakeUpdateHarness('1.0.2', { latest: '1.0.2', beta: '1.1.0-beta.1' });
  const distDir = makeTempDir('bothy-beta-tgz-');
  try {
    const tgzName = 'noharry-bothy-1.1.0-beta.1.tgz';
    const tgzPath = path.join(distDir, tgzName);
    const tgzBuf = buildFakeTgz({
      'package/package.json': JSON.stringify({ name: '@noharry/bothy', version: '1.1.0-beta.1' }),
      'package/build-meta.json': JSON.stringify({ channel: 'beta', version: '1.1.0-beta.1' }),
    });
    fs.writeFileSync(tgzPath, tgzBuf);
    const sha256 = crypto.createHash('sha256').update(tgzBuf).digest('hex');
    fs.writeFileSync(path.join(distDir, 'latest.json'), JSON.stringify({ version: '1.1.0-beta.1', file: tgzName, sha256 }));

    assert.equal(readPackageVersionFromTgz(tgzPath), '1.1.0-beta.1');
    assert.equal(await runUpdateCli(['--check', tgzPath], h.deps), 0);
    assert.equal(h.getVersion(), '1.0.2');

    assert.equal(await runUpdateCli([distDir], h.deps), 0);
    assert.equal(h.getVersion(), '1.1.0-beta.1');
    assert.equal(h.getBrokersStoppedCount(), 1);

    // Tampered manifest sha256 must fail closed before invoking npm install.
    fs.writeFileSync(
      path.join(distDir, 'latest.json'),
      JSON.stringify({ version: '1.1.0-beta.2', file: tgzName, sha256: '0'.repeat(64) }),
    );
    await assert.rejects(() => runUpdateCli([distDir], h.deps), /SHA-256 mismatch/);
  } finally {
    h.cleanup();
    fs.rmSync(distDir, { recursive: true, force: true });
  }
});
