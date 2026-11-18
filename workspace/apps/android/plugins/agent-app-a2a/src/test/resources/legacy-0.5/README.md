# Delegations as Bothy 0.4.0 left them (SDK 0.5.0)

The A2A plugin's open delegations as they were on disk before the session log (`noBackupFilesDir/a2a-delegations.json`),
for the importer of `log-as-source-detail.md` section 8.4 (one host fact `a2a/delegated{..., imported = true}` per open
delegation, with no thread: its report goes to the thread on screen, as before; then the file is deleted). Synthetic:
made on a JVM against a scripted remote agent, no real agent, profile or token.

## How it was made

`LegacyDelegationsFixtureGenerator.kt.txt` is the generator, a Robolectric test (`@Config(sdk = [28], qualifiers =
"zh")`, a Chinese persona) that was run once in this module and then deleted; to make the files again, put it back as
`src/test/java/cc/noharry/agent/appserver/a2a/LegacyDelegationsFixtureGenerator.kt` on Bothy `65cf8513` (v0.4.0's code)
and run, from `workspace/apps/android`:

```
./gradlew -PagentRuntimeDir= :agent-app-a2a:testDebugUnitTest --tests '*LegacyDelegationsFixtureGenerator'
```

`-PagentRuntimeDir=` builds against the published SDK 0.5.0 (Maven Central), the format this file stands for. The
plugin's own follower (`A2aDelegations.start`, `track`, `cancel`, `stop`) writes the file, as the hand-off tool's
`track` does on the device, polling a scripted `A2aClient` (profiles `grok-bot` and `hermes-mail`, endpoints under
`relay.example.invalid`). Times are the real clock of the run (2026-11-15); a new run gives new times.

What happened, in order:

| Task | Profile, agent | Request | What the remote answered | In the file |
|---|---|---|---|---|
| `task-trip` | grok-bot, Grok Bot | 帮我查下周五深圳到成都的机票，要靠窗 | working, relay stage `working` with two steps | yes |
| `task-mail` | hermes-mail, Hermes | 给我自己发封测试邮件 | first a question (发到哪个邮箱？, its report delivered), then followed again with the answer 发到工作邮箱 | yes, with the first request and the second hand-over's start time |
| `task-done` | grok-bot, Grok Bot | 订周六晚上的餐厅 | completed (report delivered) | no: settled |
| `task-stop` | grok-bot, Grok Bot | 找一家能修自行车的店 | the person stopped following it (`cancel`) | no: settled |
| `task-new` | hermes-mail, Hermes | 明早八点提醒我带电脑 | not polled yet when the plugin stopped | yes |

## Files

`a2a-delegations.json`: a JSON array, one object per delegation not yet settled, as `persist()` writes it:
`profileId`, `agentLabel`, `taskId`, `request` (the first request of the task, not a later answer) and `startedAt`
(epoch ms). Nothing names a conversation: 0.4.0 kept no thread for a delegation, so the importer has none to give.

## Golden

`a2a-delegations.golden.json`:

- `delegations`: what the old reader (`A2aDelegations.resume`, private) builds from each entry before following it
  again, as `A2aDelegation` (profileId, agentLabel, taskId, instruction, startedAtEpochMillis), in file order. The
  generator parsed the entries with the reader's own lines (copied from `resume`), as the reader cannot be called alone.
- `viewsBeforeStop`: the plugin's `DelegationView`s just before it stopped (settled ones included), for reference.
- `viewsAfterRestartWithoutProfiles`: what the real `resume` showed when the plugin started again on this file with no
  A2A profile saved: each entry `LOST`, with the outcome 「App 重启后没能接着跟踪（… 的配置不在了）」 and the finding
  `A2A_LOST_SETTINGS`. (With its profile present, `resume` follows the task again instead.)
- `reportsDelivered`: the reports the run handed to the conversation (`task-done` completed, `task-mail`'s question);
  delivered reports are not in the file.
