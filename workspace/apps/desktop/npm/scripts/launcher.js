'use strict';
const { spawn } = require('child_process');
const fs = require('fs');
const path = require('path');
const { ensureBothyHome, readBuildMeta } = require('./init-home');

function findJava() {
  const javaHome = (process.env.JAVA_HOME || '').trim();
  if (javaHome) {
    const exe = path.join(javaHome, 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
    if (fs.existsSync(exe)) return exe;
  }
  return process.platform === 'win32' ? 'java.exe' : 'java';
}

function splitOpts(raw) {
  if (!raw || !raw.trim()) return [];
  const matches = raw.match(/(?:[^\s"']+|"[^"]*"|'[^']*')+/g);
  return matches ? matches.map((s) => s.replace(/^(['"])(.*)\1$/, '$2')) : [];
}

function launch(mainClass, extraOptsEnvName, options) {
  const cliArgs = process.argv.slice(2);
  const isCli = Boolean(options && options.isCli);

  if (isCli && cliArgs[0] === 'update') {
    const { runUpdateCli } = require('./update');
    runUpdateCli(cliArgs.slice(1)).then(
      (code) => process.exit(code || 0),
      (err) => {
        console.error('Update failed:', err && err.message ? err.message : err);
        process.exit(1);
      }
    );
    return;
  }

  if (isCli && cliArgs.length === 1 && (cliArgs[0] === '--version' || cliArgs[0] === '-v')) {
    const meta = readBuildMeta();
    const shortCommit = meta.gitCommit && meta.gitCommit !== 'unknown' ? meta.gitCommit.slice(0, 7) : 'unknown';
    console.log(`bothy ${meta.version} (agent-runtime ${meta.agentRuntimeVersion}, git ${shortCommit}, built ${meta.builtAt})`);
    process.exit(0);
    return;
  }

  const homeInfo = ensureBothyHome();
  const env = Object.assign({}, process.env);
  if (!env.BOTHY_HOME) env.BOTHY_HOME = homeInfo.home;

  const libWildcard = path.join(__dirname, '..', 'lib', '*');
  const jvmOpts = [
    '-Dfile.encoding=UTF-8',
    ...splitOpts(env.JAVA_OPTS),
    ...splitOpts(env[extraOptsEnvName]),
  ];
  const javaExe = findJava();
  const args = [...jvmOpts, '-cp', libWildcard, mainClass, ...cliArgs];

  const child = spawn(javaExe, args, { stdio: 'inherit', env });
  const ignoreSigint = () => {};
  process.on('SIGINT', ignoreSigint);
  const forwardTerm = () => {
    try { child.kill('SIGTERM'); } catch (_) {}
  };
  process.on('SIGTERM', forwardTerm);

  child.on('error', (err) => {
    process.off('SIGINT', ignoreSigint);
    process.off('SIGTERM', forwardTerm);
    if (err && err.code === 'ENOENT') {
      console.error('Error: Java 17+ is required to run Bothy, but `java` was not found in PATH or JAVA_HOME.');
      console.error('  Windows : winget install EclipseAdoptium.Temurin.17.JDK');
      console.error('  macOS   : brew install openjdk@17');
      console.error('  Linux   : sudo apt install openjdk-17-jre-headless');
      process.exit(127);
    }
    console.error('Failed to launch Bothy:', err && err.message ? err.message : err);
    process.exit(1);
  });

  child.on('exit', (code, signal) => {
    process.off('SIGINT', ignoreSigint);
    process.off('SIGTERM', forwardTerm);
    if (signal) {
      process.kill(process.pid, signal);
    } else {
      process.exit(code === null ? 1 : code);
    }
  });
}

module.exports = { launch };
