# Plugin conversation state

A2A delegation state comes from facts in the app server's host stream. The `delegated` fact identifies the task,
profile, request and originating thread. `state` records meaningful progress changes, `report` records a settled
result or question before handing it to the conversation, and `answered` closes a pending question. Identical polls
do not append. Questions expire by their logged time after thirty minutes.

Reports use `a2a:<task>:<number>` delivery keys and retain their originating thread. The journal keeps a pending
report until P12's durable completion record appears. Startup replays pending reports with the same key; it resumes
polling only tasks whose facts still say they are open. Report pictures are host blobs, referenced as
`generated-images/_host/<sha256>.<extension>`. New reports create no generated-image files.

Task registration, cancellation and startup recovery share one lifecycle mutex. A task has one polling owner;
recovery rereads its current state before starting or settling it. Large requests, progress and reports keep their
full JSON in host blobs and store only metadata and the payload hash in facts and projection snapshots. The journal
materializes that text outside the reducer. Arbitrary remote task ids stay intact in the body; long idempotency keys
use a stable digest to fit the SDK's key limit.

The 0.5 delegation file is read once, and every valid row is appended durably with its task key before the file is
deleted. Retrying an interrupted import does not duplicate rows. Imported tasks have no originating thread and keep
the previous fallback to the conversation on screen. Invalid source data remains available for repair.

The person's memory book remains `files/user-memory/memories.json`. A successful `user_memory` call appends a
`changed` thread fact containing its operation, memory id and category before returning. Its content already appears
in the tool arguments. Page edits stay in the personal book.

The A2A plugin's public data classes add thread/context and delivery identity fields. `A2aDelegationSink.track`
becomes suspending so the handoff fact is durable before the tool returns; `answered` is also suspending. Plugin
callers must recompile for the 0.6.0 transition.
