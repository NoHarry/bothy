'use strict';
const { spawnSync } = require('child_process');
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

function parseJavaMajor(versionText) {
  const m = versionText.match(/version "(\d+)(?:\.(\d+))?/);
  if (!m) return null;
  const first = Number(m[1]);
  return first === 1 && m[2] ? Number(m[2]) : first;
}

try {
  const info = ensureBothyHome({ refreshExample: true });
  const meta = readBuildMeta();
  console.log('');
  console.log(`Bothy CLI v${meta.version} installed successfully.`);
  console.log(`  BOTHY_HOME : ${info.home}`);
  console.log(`  Config     : ${info.configPath}${info.createdConfig ? ' (created)' : ' (preserved)'}`);
  console.log(`  Agents MD  : ${info.agentsPath}${info.createdAgents ? ' (created)' : ' (preserved)'}`);
  console.log(`  Examples   : ${info.examplePath} (updated with all endpoint templates)`);
  console.log(`  Data dir   : ${info.dataDir}`);
  console.log(`  Run dir    : ${info.runDir}`);

  const probe = spawnSync(findJava(), ['-version'], { encoding: 'utf8' });
  if (probe.error) {
    console.warn('\n[WARN] Java 17+ was not found in PATH / JAVA_HOME.');
    console.warn('       Install Java 17+ before running `bothy`:');
    console.warn('       - Windows : winget install EclipseAdoptium.Temurin.17.JDK');
    console.warn('       - macOS   : brew install openjdk@17');
    console.warn('       - Ubuntu  : sudo apt install openjdk-17-jre-headless');
  } else {
    const out = `${probe.stderr || ''}\n${probe.stdout || ''}`;
    const major = parseJavaMajor(out);
    if (major !== null && major < 17) {
      console.warn(`\n[WARN] Detected Java ${major}, but Bothy requires Java 17+.`);
    }
  }
  console.log('\nNext steps:');
  console.log('  1. Open Bothy directly:  bothy');
  console.log('  2. Configure inside TUI: /connect (add provider & API key), /models (switch model), /config');
  console.log(`  3. Or edit OpenCode-style config directly: ${info.configPath}`);
  console.log('  4. Update later: bothy update <path/to/bothy-latest.tgz>');
  console.log('');
} catch (err) {
  console.warn('[bothy postinstall] Warning:', err && err.message ? err.message : err);
}
