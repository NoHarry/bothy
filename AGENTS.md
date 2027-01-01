# Bothy: agent map

Open-source multi-platform demo app (MIT) built on [KMP Agent Runtime](https://github.com/NoHarry/kmp-agent-runtime) (`cc.noharry:agent-*`, Protocol v3, pure-Kotlin `.flog` storage, zero SQLite/cinterop). Generic runtime capabilities belong in the SDK repo; demo MCP services, persona, wake/voice, and UI live here.

## Layout

- `workspace/apps/android/` — Car/tablet app (`bothy-app`, `bothy-server`, `bothy-protocol`, `bothy-voice`, `bothy-llm`, `bothy-playground`), shared KMP/CMP mobile layers (`bothy-client`, `bothy-ui`, `bothy-mobile-core`, `bothy-mobile-server`, `bothy-mobile-android`, `bothy-ios-framework`), first-party source plugins (`plugins/agent-*`), and Node/voice `tools/`. See [workspace/apps/android/AGENTS.md](workspace/apps/android/AGENTS.md).
- `workspace/apps/desktop/` — JVM desktop suite (`bothy-desktop-process`, `bothy-desktop-tools`, `bothy-desktop-protocol`, `bothy-desktop-server`, `bothy-tui`, Compose Desktop `bothy-desktop-gui`, and `@noharry/bothy` npm wrapper). See [workspace/apps/desktop/AGENTS.md](workspace/apps/desktop/AGENTS.md).
- `workspace/apps/ios/` — Native iOS shell (`BothyKmp.xcodeproj`) linking `BothyMobileUi.xcframework`; verified on macOS via `workspace/apps/ios/scripts/verify_ios.sh`.
- `workspace/bench/` — Offline/device Inspect AI benchmark suite (`workspace/bench/README.md`).
- `docs/design/` — Long-lived architecture design docs.
- `scripts/` — Lean stdlib verification runner (`check.py`) and gates (`lint_public_hygiene.py`, `lint_quality.py`, `quality-baseline.json`, `test_scripts.py`).

## Cross-Repo SDK Resolution

- Bothy consumes `cc.noharry:agent-{bom,runtime,kit,app-protocol}` at `agentRuntimeVersion` in `workspace/apps/{android,desktop}/gradle.properties` (Maven Central for releases; `mavenLocal()` automatically when `-SNAPSHOT`).
- Override locally with `-PagentRuntimeDir=/path/to/kmp-agent-runtime` (composite build) or `-PagentRuntimeRepo=<dir>`. Edit/test/commit runtime changes only in the SDK repo.

## Irreducible Rules & Pitfalls

- **Public-repo hygiene**: Never commit secrets, employer/internal terms, `local.properties`, keystores, `.bothy-denylist.local`, or `harness/.local/`. Git author must stay `NoHarry <noharry@users.noreply.github.com>` (`git config --local`).
- **Composite SDK isolation**: When validating against a local runtime checkout (`-PagentRuntimeDir` or `-PagentRuntimeRepo`), isolate published artifacts or composite state from production Maven Central configs; revert temporary local-only flags before committing.
- **No test/oracle weakening**: Never delete/weaken assertions, golden fixtures, or replay oracles just to make checks pass; never suppress static errors (`@SuppressWarnings`, `# type: ignore`, `@ts-ignore`) without justification.
- **Keep business code under `workspace/`**: Do not create top-level `src/`, `tests/`, `app/`, or `lib/`.
- **CLAUDE.md**: Keep `CLAUDE.md` as a thin `@AGENTS.md` pointer; put repo rules here.

## Commands

```bash
python3 scripts/check.py --pre-commit          # fast staged hygiene + quality gate (<1s)
python3 scripts/check.py --quick               # hygiene, quality, Python script & Node tests (requires node)
python3 scripts/check.py --desktop             # desktop tests, checkDesktopBoundaries (incl. GUI when Android SDK present), installDist
python3 scripts/check.py --bench               # desktop host benchmark security tests (requires uv + desktop installDist)
python3 scripts/check.py --android             # android/KMP/plugin tests, boundaries, apiCheck
python3 scripts/check.py --android-build       # android assemble/lint (incl. mobile R8), androidTest & iOS KLIB compile
python3 scripts/check.py --all                 # quick + desktop + bench + android + android-build (+ iOS on macOS)
python3 scripts/check.py --install-hooks       # activate .githooks/{pre-commit,pre-push}
```

## Mechanically Enforced (Not Repeated Here)

- **Git hooks & CI** (`.githooks/`, `.github/workflows/ci.yml`): public hygiene (`lint_public_hygiene.py`, outgoing commit scan on `pre-push`, fail-closed on Git errors), quality drift gate (`lint_quality.py`: `max_file_lines=1000`, `max_function_lines=50` on production code, test source sets exempt, no empty `catch`, no `System.out.println` / bare `println(` in production), Python script tests, Node tests, desktop host bench security tests, and fail-closed Desktop/Android CI.
- **Gradle & JUnit gates**: `checkModuleBoundaries`, `checkPluginsStandAlone` (includes `checkNoConversationFiles`), `checkDesktopBoundaries` (including Compose Desktop GUI when enabled), `:agent-*:apiCheck`, `ReleaseHardeningTest` (`bothy-server` FQN visibility, full Android module & plugin namespace isolation, `minSdk=26`, zero desugaring, `providerConcurrency`, Android-safe regexes, empty asset keys, unshrunk `bothy-app`), `MobileReleaseHardeningTest`, `SchemaFilesTest`, `ProtocolRoutesTest`, and `FindingWordingUiTest`.
