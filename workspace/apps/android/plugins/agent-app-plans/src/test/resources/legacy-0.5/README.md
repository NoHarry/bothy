# Plans as Bothy 0.4.0 left them (SDK 0.5.0)

The plans plugin's book as it was on disk before the session log (`files/plans/plans.json`), for the importer of
`log-as-source-detail.md` section 8.4 (`plans.json` becomes the host fact `plans/imported{plans, history}`, key
`import-0.5`, and the file is then the book's cache). Synthetic: no person's data, made on a JVM.

## How it was made

`plans/LegacyPlansFixtureGenerator.kt.txt` is the generator, a Robolectric test (`@Config(sdk = [28], qualifiers =
"zh")`, a Chinese persona) that was run once in this module and then deleted; to make the files again, put it back as
`src/test/java/cc/noharry/agent/appserver/plans/LegacyPlansFixtureGenerator.kt` on Bothy `65cf8513` (v0.4.0's code) and
run, from `workspace/apps/android`:

```
./gradlew -PagentRuntimeDir= :agent-app-plans:testDebugUnitTest --tests '*LegacyPlansFixtureGenerator'
```

`-PagentRuntimeDir=` builds against the published SDK 0.5.0 (Maven Central), the format these files stand for. The
plugin runs on the app server's `PluginHost` and its own code writes the book: plans made through the `plan_manage`
tool as a run makes them, watches put in the book as the tool keeps them (the tool's server check needs a live MCP
server), and the alarm check (`PlanRunner.check`), the watch hook (`PlanRunner.conditionMet`), the page switch
(`PlanRunner.setEnabled`) and the runaway guard (`PlanRunner.pauseRunaway`) firing, missing and pausing them. Times are
the real clock of the run (2026-11-15, zone Asia/Shanghai); ids are random. A new run gives new ids and times, not the
same bytes.

## Files

`plans/plans.json` (`{version: 1, plans, history}`, one line, as `encodePlanFile` writes it), 13 plans in the order the
book keeps them:

| Title | Trigger | State | How |
|---|---|---|---|
| 拿快递 | once, 2 h ahead | active, `said` kept | tool `create` with `in_minutes` and `said` |
| 工牌 | repeat weekdays 08:00 | paused (`enabled: false`) | tool `create`, then `pause` |
| 天气 | repeat daily 07:30 | active, instruction only (a task) | tool `create` |
| 周会 | repeat weekly Mon, Wed 21:30 | active | tool `create` |
| 开窗 | watch, resource `aqi` below 50, repeats | active, one action (an automation, no words) | book |
| 机票 | watch, tool `search-flight` with arguments, `itineraries.0.price` below 800 | active | book |
| 高温 | watch, `temperature` above 30, once | ended `done`, fired once | `conditionMet` with reading 31 |
| 开灯 | watch, `aqi` below 80, repeats, one action | paused by the runaway guard | `pauseRunaway` |
| 喝水 | once, due during the run | ended `done`, fired once | alarm check |
| 咖啡 | once, due, instruction only | ended `done`, fired once (handed over as a task) | alarm check |
| 开会 | once, 10 min past | ended `done`, fired late | alarm check |
| 交水费 | once, 3 h past | ended `missed`, never fired | alarm check |
| 晾衣服 | once, due while paused | ended `missed` (paused through its time) | switched off, time passed, switched on, alarm check |

History (newest first, as `PlanBook.record` keeps it), one row per firing with its note as a `Finding`:
`PLANS_NOTE_RUNAWAY` (开灯), `PLANS_NOTE_REMINDED` (高温), `PLANS_NOTE_PAUSED_DUE` (晾衣服), `PLANS_NOTE_MISSED`
(交水费, `at` is the missed time), `PLANS_NOTE_LATE` with args `["10"]` and `count` 10 (开会), `PLANS_NOTE_HANDED` (咖啡),
`PLANS_NOTE_REMINDED` (喝水).

`plans/plans-text-notes.json` is the same book with the `PLANS_NOTE_REMINDED` rows' notes written as the text `"已提醒"`,
as Bothy wrote notes before they were findings; 0.4.0 still reads such a file (the reader turns the text into a `TEXT`
finding), so a device upgraded through older versions can hold it. It is the one file here edited by the generator
rather than written by the plugin.

## Goldens

What the old reader returns, `decodePlanFile` (which `PlanBook` loads with), encoded with the protocol's own
serializers (`ProtocolJson`, pretty-printed; null fields omitted):

- `plans/plans.golden.json`: `plans` (each `Plan`: id, title, message, instruction, trigger with `atMillis` /
  `minuteOfDay` and `days` / `watch` with `holdSeconds` and `repeat`, enabled, createdAtMillis, lastFiredAtMillis,
  lastDueAtMillis, firedCount, end, said, actions), `history` (each `PlanFiring`: planId, title, atMillis, note) and
  `active` (the ids of plans still going: enabled and not ended).
- `plans/plans-text-notes.golden.json`: `history` of the text-note file; the text notes read as `{"code":"TEXT","args":["已提醒"]}`.

An importer test asserts that `plans/imported` carries exactly these plans and rows.
