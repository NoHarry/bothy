'use strict';
const { spawnSync } = require('child_process');
const { ensureBothyHome, readBuildMeta } = require('./init-home');
const { resolveJava } = require('./java-runtime');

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

  const javaInfo = resolveJava();
  if (javaInfo.source === 'bundled') {
    console.log(`  Runtime    : bundled JRE (${javaInfo.packageName})`);
  } else {
    const probe = spawnSync(javaInfo.executable, ['-version'], { encoding: 'utf8' });
    if (probe.error) {
      console.warn('\n[WARN] Bundled Java runtime was not installed and Java 17+ was not found in PATH / JAVA_HOME.');
      console.warn('       Reinstall without --no-optional (`npm install -g @noharry/bothy`) or install Java 17+.');
    } else {
      const out = `${probe.stderr || ''}\n${probe.stdout || ''}`;
      const major = parseJavaMajor(out);
      if (major !== null && major < 17) {
        console.warn(`\n[WARN] Detected Java ${major}, but Bothy requires Java 17+.`);
      }
    }
  }
  console.log('\nNext steps:');
  console.log('  1. Open Bothy directly:  bothy');
  console.log('  2. Configure inside TUI: /connect (add provider & API key), /models (switch model), /config');
  console.log(`  3. Or edit OpenCode-style config directly: ${info.configPath}`);
  console.log('  4. Update later: bothy update');
  console.log('');
} catch (err) {
  console.warn('[bothy postinstall] Warning:', err && err.message ? err.message : err);
}
