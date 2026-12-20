'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawn } = require('node:child_process');

const {
  parseBrokerPid,
  isProcessAlive,
  stopRunningBothyBrokers,
} = require('../scripts/broker-cleanup');
const {
  detectInstallPrefix,
  resolveNpmTarget,
} = require('../scripts/update');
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
