# Plan delivery integration regression

- Scope: the plans plugin and the app server's durable delivery queue, using the cumulative log implementation.
- Change: promote the independent review scenario to `PlanDeliveryIntegrationTest`, on API 33 apart from the plans fixtures' API 28 sandbox. It installs the real server and plans plugin, executes MCP actions over loopback HTTP, and sends deliveries through the actual runtime queue. No model is used for reminders.
- Assertions: durable fired/action/result facts precede queue/claim/completion; a complete durable recorded span precedes completion; closing and reopening the store with a pending handoff never repeats the MCP effect; action and reminder history appear once each; a dropped handoff never claims reminder success.
- Validation: independent scenario passed before promotion against SDK snapshot `498e83d`; the full plans module passed 49 tests with no failures, errors or skips; repository quality checks passed for this checkpoint.
- Boundary: restart is a controlled store/plugin teardown and reinstallation in Robolectric. Device power-loss and long-duration acceptance remain separate checks. No release, publication or device installation is part of this change.
