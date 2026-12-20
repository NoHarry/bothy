'use strict';
const fs = require('fs');
const path = require('path');

const BUNDLED_TARGETS = {
  'win32-x64': '@noharry/bothy-jre-win32-x64',
  'darwin-arm64': '@noharry/bothy-jre-darwin-arm64',
  'darwin-x64': '@noharry/bothy-jre-darwin-x64',
  'linux-x64': '@noharry/bothy-jre-linux-x64',
  'linux-arm64': '@noharry/bothy-jre-linux-arm64',
};

function resolveBundledJava() {
  const pkgName = BUNDLED_TARGETS[`${process.platform}-${process.arch}`];
  if (!pkgName) return null;
  try {
    const mod = require(pkgName);
    if (mod && typeof mod.javaPath === 'string' && fs.existsSync(mod.javaPath)) {
      return { executable: mod.javaPath, source: 'bundled', packageName: pkgName };
    }
  } catch (_) {}
  return null;
}

function resolveJava() {
  const override = (process.env.BOTHY_JAVA_BIN || '').trim();
  if (override && fs.existsSync(override)) {
    return { executable: override, source: 'override', packageName: null };
  }
  const bundled = resolveBundledJava();
  if (bundled) return bundled;

  const javaHome = (process.env.JAVA_HOME || '').trim();
  if (javaHome) {
    const exe = path.join(javaHome, 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
    if (fs.existsSync(exe)) {
      return { executable: exe, source: 'java_home', packageName: null };
    }
  }
  return {
    executable: process.platform === 'win32' ? 'java.exe' : 'java',
    source: 'path',
    packageName: null,
  };
}

module.exports = { BUNDLED_TARGETS, resolveBundledJava, resolveJava };
