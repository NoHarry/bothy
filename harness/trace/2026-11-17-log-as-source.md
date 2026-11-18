# Session log migration

## Objective

Complete the approved SDK and host migration to one append-only conversation log and rebuildable projections.
Keep private legacy data outside the repositories. Publishing and release tags remain a separate owner decision.

## Steps executed

- Continued the existing L10 fixes and L11/L12 work in isolated SDK worktrees; host integration uses the existing
  migration branch. Each unit receives an independent review before cumulative integration.
- Completed L12's recorded exchanges, host projections, facts and usage. Independent probes caught a side-usage
  append crossing into a successor turn and a nested exec runtime's events crossing collectors. Both probes fail
  before their fixes and pass afterwards. The SDK migration branch includes checkpoint `d67b1e9`.
- Continued L10's snapshot tolerance and consistent live/persisted credential views. Independent review reproduced
  a streaming leak for self-overlapping registered values and verified the fix across chunk boundaries. The original
  0.5 host-view fixtures remain unchanged; comparisons preserve deterministic item order and explicitly handle
  concurrent ordering differences.
- Completed L11's public v3 record mirror, trajectory and host integration. The diagnostic tools read SQLite records,
  blob parts and message references directly; tests include a live WAL copy and torn-copy retry.
- Removed the retired small-talk companion: implementation, settings, health check, protocol routes, embedded-key
  packaging, tablet/phone UI, resources and voice dispatch. Independent realtime voice and its memory-profile tests
  remain. A saved retired settings section now falls back to General after an upgrade. Tests exclusively for the removed feature were removed with it; protocol schemas were regenerated.
- Began L13's child conversations and durable report acknowledgement. A report stays pending until the report turn's
  start is durable; the host's board and accounting read rebuildable projections.

## Decisions made

- Preserve the approved 0.6.0 scope and the original independent reference fixtures.
- Treat credential handling as a host-view boundary while retaining the model's intended history.
- Run the SDK gate and the host composite build sequentially because they share SDK build output directories.
- Keep physical-device evidence distinct from JVM or emulator evidence; do not infer hardware power-loss results.

## Validation results

- L12: SDK `apiCheck ciCheck` passed; runtime 1914 tests, zero failures, seven skipped; app server 658 tests, zero
  failures. Independent race, cross-runtime idempotency and nested event-isolation probes passed after the fixes.
- L11 diagnostic tools: 95 Python tests passed, one skipped; syntax compilation and whitespace checks passed.
- L11 SDK `apiCheck ciCheck` and instrumented-test Kotlin compilation passed: runtime 1758 tests with zero failures
  and three skips, app server 659 tests with zero failures, model services 48 tests with zero failures. Additional
  cursor-overflow, reference-boundary and wall-clock-reversal checks passed.
- Bothy's complete validation against L11 passed build, architecture lint, tests, API checks and verification in
  97.69 seconds. Bothy's public device-test Kotlin compilation also passed; no physical device test was claimed.
- Companion removal: protocol schema generation, protocol tests and the complete server/app unit-test tasks passed.
  Full host validation passed build, architecture, test and verification in 77.24 seconds.
- Cumulative integration of L10-L13 and its SDK gate remain in progress. A separate independent real-turn
  probe exposed automatic large-string blobs becoming visible too late for the fold; repair and regression checks
  are required before final acceptance.

## Files changed

The host changes span the on-device model adapter, trajectory UI text and public cold-read device coverage. Later
host units cover protocol paging, plugin facts, side-call accounting and voice history. SDK changes stay in its own
repository; no runtime implementation is copied into this host repository.

## Lessons learned

Independent reference comparisons and adversarial scheduling probes complement rebuild-from-scratch checks.
A shared implementation on both sides of an assertion can agree on the same wrong result. New automatically
extracted blobs also need to be readable during the append's projection fold, before their transaction is queued.

## Remaining work

Complete and independently review the remaining dependency-ordered units, cumulative gates, count-only legacy import
smoke and the approved device checks. Do not mark physical durability or release readiness complete without evidence.
