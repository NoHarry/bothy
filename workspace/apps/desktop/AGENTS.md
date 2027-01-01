# Desktop Workspace Map

JVM desktop suite (`BOTHY_HOME` defaults to `~/.bothy`) consuming `cc.noharry:agent-*` via `agentRuntimeVersion` in `gradle.properties` (automatically resolves `mavenLocal()` when `-SNAPSHOT`; override with `-PagentRuntimeDir=<path>`).

## Modules

- `bothy-desktop-process` — Cross-platform process groups, subreaper/JobObject cleanup, env sanitization.
- `bothy-desktop-tools` — Workspace filesystem/patch/shell tools, checkpoints, and sandboxing.
- `bothy-desktop-protocol` — Desktop JSON-RPC 2.0 extensions (depends only on `agent-app-protocol` and `:bothy-desktop-process`).
- `bothy-desktop-server` — Headless server, `DesktopLauncher` facade, ACP/exec modes, and plugin/MCP wiring.
- `bothy-tui` — Terminal UI frontend (accesses server only via `agent-app-protocol` and `DesktopLauncher`).
- `bothy-desktop-gui` — Compose Desktop frontend on `:android:bothy-ui` + `:android:bothy-client` (`DesktopLauncher` only).
- `npm/` — `@noharry/bothy` CLI launcher, JRE bundles, and release packaging (`pack-beta.sh`, `beta-runtime-ref.txt`).

## Irreducible Pitfalls

- **`npm/AGENTS.md` is product content, not repo harness**: It is packaged into `@noharry/bothy` and installed as default `~/.bothy/AGENTS.md`. Do not treat it as repository instructions.
- **Test env isolation**: Unset `DEEPSEEK_API_KEY` when running desktop server tests (`scripts/check.py --desktop` handles this automatically) so local shell credentials do not leak into default-config tests.
- **Beta release pin (`npm/beta-runtime-ref.txt`)**: Keep at its fail-closed placeholder on `main` until pinning a pushed 40-char `kmp-agent-runtime` SHA for `.github/workflows/release-beta.yml` (`npm/pack-beta.sh` supports local zero-Maven-quota beta tarballs).

## Commands

```bash
python3 ../../../scripts/check.py --desktop
./gradlew :bothy-desktop-gui:test :android:bothy-client:jvmTest --console=plain
node --test npm/test/npm-scripts.test.cjs
```
