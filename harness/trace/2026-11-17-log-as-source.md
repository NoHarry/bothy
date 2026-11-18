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
- Run the SDK gate and the host composite build sequentially when they share physical SDK build output directories;
  isolated SDK worktrees allow the final gates to run in parallel without sharing those outputs.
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

The host migration and clean no-key gates are complete. Keep the remaining performance limits and unperformed long
observations explicit. Physical ignition-cut durability and release readiness remain unverified; publishing and
release tags require a separate owner decision.

## L15 host prompt integration

The cumulative SDK gate passed after the app-server cutover, including Android shared-test compilation. Host integration found one assertion still expecting the old copied session context inside the host prompt. It now verifies that history stays outside that prompt, while retaining all skill-selection, full-body and size checks. The SDK's actual model-request history and quoted-exchange integration tests remain the history oracle. The host prompt suite passed after this deliberate 5.5 behavior migration; complete integration validation is rerun after the remaining unit merges.

## L16-L21 cumulative review and cut-over checks

The cumulative SDK gate passed API, source, catalogue, lint, sample builds and shared Android-test compilation:
1,905 runtime tests and 741 app-server tests, zero failures; six optional skips across those suites. Independently
reviewed usage, atomic recorded deliveries, media reconstruction and the recorded-reply bridge are integrated.
The late-page transcript regression retains live approval decisions and streamed text; its independent controlled
probes and complete 714-test app-server suite passed before integration. Clear completion reopens recorded-turn
admission before notifying callers, with an explicit callback regression.

The cards restart suspicion was disproved with the actual plugin and published state: enriched offers restore
without a new write, registered credentials stay hidden live and after reopen, and personal text remains visible.
The complete page and image suites also passed. Physical measurements use a separate synthetic test package;
partial or failed benchmark runs are not acceptance evidence. Long observation and actual power cuts remain pending.

A project memory entry records the observed Gradle composite-output collision and requires sequential builds or
separate SDK worktrees; see `harness/memory/tool-environment-lessons.md` (`mem-2026-11-17-001`). New source checks
reject conversation file writers outside explicitly reviewed import/configuration/cache files.

## L17 and L20 plugin state

Plugin facts and reliable delivery now use the shared conversation store. Delivery acknowledgements require the
real durable target record; recorded exchanges commit as one transaction. Independent crash-prefix probes found
premature acknowledgement and verified recovery with one model-history exchange and one side-usage contribution.
A real refused-clear probe verifies that existing pending delivery resumes without another producer call.

A2A delegation, progress, report and answer facts rebuild the open set, questions and pending deliveries. Reports
retain their original thread and stable delivery key, and pictures use host blobs. The old delegation file is deleted
only after all keyed import records commit. The personal memory book stays separate; successful model tool mutations
append a durable `changed` thread fact before returning, while page edits append no conversation fact.

Independent scheduling probes reproduced duplicate task followers, stale startup settlement and cancellation during
the first handoff. Additional probes reproduced the fact-size and key-length limits. The implementation serializes
task lifecycle, stores large text in immutable blobs and hashes only oversized fact keys. The corresponding probes
are retained as regressions; the same reviewer reruns them against the final checkpoint.

Bothy's complete validation passed after consuming the compatible media and voice integration baseline: 1036 tests,
zero failures or skips, with build, API, architecture and repository checks. The subsequent A2A/memory regression gate
passes all plugin tests and API checks; final cumulative validation repeats after independent review.

The cumulative Bothy integration passed complete validation in 144.27 seconds, including the new file gate and its
independent regression cases. The gate also rejects the existing generic atomic-file helper outside reviewed cache
and personal-book files; settings/debug image generations retain their explicitly designed cache behavior.

## Final Bothy documentation and plan delivery regression

The reviewed migration guide and bilingual README/storage descriptions are integrated. The source gate now also
recognizes generic atomic writers; all ten gate regressions and the 65-source production scan pass. The formal
plan-to-delivery regression uses the real plugin, loopback MCP action and durable runtime queue, including pending
recovery and dropped deliveries. The complete plans module passed 49 tests with no failures, errors or skips, plus
its API check and the source gate. Normal checkpoint hooks and public hygiene passed. These targeted checks use
the isolated cumulative SDK snapshot; final complete validation follows the final SDK performance integration.

## Physical upgrade and performance follow-up

The in-place upgrade preserved all 21 conversations visible before the upgrade, with unchanged titles and no
upgrade-failed state. All 46 user messages, 46 replies, 131 tool argument texts and 130 nonempty tool results were
retained byte-for-byte. The 37 removed transcript rows were redundant runtime-result rows repeating assistant
replies. Legacy protocol ids may change across this migration; after the cut-over, all 232 transcript rows in those
21 conversations retained their new ids and every serialized item field across a process restart. No microphone
capture was performed; microphone and accessibility permissions were restored after the checks.

The isolated synthetic recheck distinguishes performance actions from their measured results. Lazy P6/P7 folding
(M2) and the 128-record snapshot / 20-turn P4 window (M3) are implemented and independently reviewed. Measured
producer append CPU p95 remains 2.905 ms for 8 KiB facts and 12.915 ms for 64 KiB facts, above the 2 ms threshold.
The 50k-record thread-open p95 remains 418.682 ms, above 300 ms; five repeated opens use the warm OS page cache.
The FULL/NORMAL flush ratio triggered the M1 change from 50 to 200 ms for unwaited linger. That change preserves
FULL durability and waited-flush urgency and passed focused store/failure checks; post-change device timing is not
yet claimed.

A controlled private-copy benchmark measured the legacy importer itself at 9.769 seconds, crossing M7's 5-second
threshold. It retained its input digest and passed repeated-import and cold-reopen checks. Per-thread import on
first open with legacy-title listing is implemented. On the final SDK snapshot, preparation took 50.788 ms and the
initial list 5.690 ms (56.478 ms together). The first thread ensure/open took 100.109 / 7.320 ms, or 163.907 ms
including preparation and listing. Draining the remaining targets took 9,576.608 ms; total importer work remained
9,727.505 ms, and the whole measured path 9,740.515 ms. This improves first access, without claiming that the
complete import is faster. All 96 listed conversations imported successfully: 46 turns, 1,372 messages and 55 images;
the database was 21,733,376 bytes. Immutable-input, existing-title, repeated-import and cold-reopen count/status/seq
checks all passed. A fast query after initialization is not used as import timing.

The FULL-WAL process-kill check recovered all 1,025 committed records and their complete checksums, with
`quick_check=ok`. This establishes process SIGKILL recovery while kernel and OS caches remain. One-day queued
flush observation, one-week growth and twenty physical ignition power cuts remain unperformed under the agreed
quick-validation scope. The final Bothy gates below consume the on-demand import implementation and the independently
reviewed cold-projection restoration repair.

## Initial cumulative clean Bothy gates

The host sources at `94430121` plus this trace and the diagnostics-comment correction were frozen while consuming
the isolated SDK `d92c36cd345a9a4e2b6c06c2843d32fd439a90e0`. Gradle `clean` passed in 20 seconds, followed by
complete validation with `bothyEmbedLocalKeys=none`: build, architecture lint, tests and repository verification all
passed in 216.69 seconds. Fresh XML results contain 1,061 tests across 201 suites, with zero failures, errors or
skips; plans contributes 49 tests. The source gate passed all ten regressions and scanned 65 production sources.

The additional no-key `assembleDebug`, `assembleRelease`, `compileDebugAndroidTestKotlin` and
`checkNoConversationFiles` invocation passed in 77 seconds, including the release shrinker and Android test compile.
The SDK gate uses a different physical SDK worktree, so these host builds share no mutable Gradle outputs with it.
No APK installation, publication, release tag or remote push was performed by this validation task.

## Final repaired SDK snapshot

The SDK's clean cumulative gate found a late projection registered after exact snapshot restoration observing an
empty fold. The independently reviewed repair restores the fold's logical sequence watermark; the original failing
plugin-facts check and controlled regressions pass. Host validation then repeated from another clean against the
isolated SDK `97cf14e4c2078c540f34be83b9f70d9edb1a03cb`, with no host behavior change and no weakened oracle.

This final clean passed in 6 seconds. Complete no-key host validation passed build, architecture, all tests and
repository verification in 164.24 seconds: 1,061 tests across 201 suites, zero failures, errors or skips. The full
plugin suites are included. No-key debug/release assembly, Android-test Kotlin compilation and the source gate
then passed in 88 seconds, including all ten file-gate regressions and the 65-source production scan. This final
result supersedes the earlier SDK snapshot for acceptance; its earlier green run remains recorded above.
