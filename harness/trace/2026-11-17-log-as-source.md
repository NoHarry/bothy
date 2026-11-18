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
- Completed L13 child conversations and report acknowledgement. Independent probes cover wait-result crashes,
  close/spawn admission, deletion, global capacity, store leases and cold board/accounting restoration.
- Added protocol-2 transcript paging to both console and phone timelines, preserving live updates and stable folds.
  Earlier rows keep the reading position; paging skips ephemeral ids, disables duplicate clicks and offers retry.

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
- L10 final SDK gate passed: runtime 1915 tests, zero failures, five optional skips. L13 runtime passed 1945 tests,
  zero failures, seven optional skips, shared Android-test compilation and API/catalog checks. Cumulative host
  storage integration continues in L14. The large-string blob fold regression is fixed and independently verified.
- Protocol-2 client: 32 tests passed, including an independent version-1 decoder and paging/live-update races.
  Host protocol tests (8), app tests (247), server compilation and two paging UI interaction tests passed.
  Full validation against the protocol-only SDK snapshot stops at route parity: `thread/readOlder` awaits L15
  server wiring. The route guard remains unchanged; full validation repeats against the cumulative SDK.
- L14 importer: four independent probes failed before and passed after fixes for malformed legacy rows, native
  tombstones and usage duplication. A private import smoke reported counts only; lifecycle review remains in progress.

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

## L15 host prompt integration

The cumulative SDK gate passed after the app-server cutover, including Android shared-test compilation. Host integration found one assertion still expecting the old copied session context inside the host prompt. It now verifies that history stays outside that prompt, while retaining all skill-selection, full-body and size checks. The SDK's actual model-request history and quoted-exchange integration tests remain the history oracle. The host prompt suite passed after this deliberate 5.5 behavior migration; complete integration validation is rerun after the remaining unit merges.
