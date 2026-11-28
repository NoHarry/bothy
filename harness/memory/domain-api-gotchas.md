# 领域和 API 陷阱

累积的领域特定陷阱和 API 怪癖知识。
在底部追加新条目。永不删除现有条目。

## 格式

每个条目遵循此结构：
- **日期**：YYYY-MM-DD
- **来源**：这是在哪里发现的（例如：`harness/trace/2026-01-15-user-api.md`）
- **上下文**：正在做什么
- **陷阱**：出了什么问题或令人惊讶的事
- **解决方案**：如何正确处理

---

<!-- 示例条目（添加真实条目时删除此例）：

### [2026-01-15] API 分页返回空的最后一页

- **来源**：`harness/trace/2026-01-15-user-list-feature.md`
- **上下文**：从 /api/users 获取分页用户列表
- **陷阱**：最后一页返回 200 和空数组而不是 404
- **解决方案**：检查数组长度而不是 HTTP 状态码来判断是否结束

-->

### [2026-11-18] Bind background operations to their owner's lifetime

- **ID**：mem-2026-11-18-001
- **Type**: procedural
- **Scope**: project
- **Status**: active
- **Confidence**: high
- **Evidence**: `workspace/apps/android/plugins/agent-app-a2a/src/test/java/cc/noharry/agent/appserver/a2a/A2aJournalLifecycleTest.kt`; `workspace/apps/android/plugins/agent-app-plans/src/test/java/cc/noharry/agent/appserver/plans/PlanLogRecoveryTest.kt`.
- **来源**：`workspace/apps/android/plugins/agent-app-a2a/src/test/java/cc/noharry/agent/appserver/a2a/A2aJournalLifecycleTest.kt`
- **上下文**：后台任务、调用者协程和可清除的会话存储有不同生命周期。
- **陷阱**：只取消后台 follower，不能阻止仍在等待旧 follower 清理的外部调用继续写入替换后的存储；宽松的旧数据解码还可能静默丢弃嵌套动作。
- **解决方案**：把写入事务绑定到 owner 的子协程，同时保留调用者的取消与因果上下文；清除后拒绝旧事务。导入前严格验证已知嵌套字段，失败时保留原始文件，成功后归档原始字节。
- **验证证据**：`A2aJournalLifecycleTest.aDuplicateTrackWaitingForOldCleanupCannotWriteIntoTheClearedStore`、`PlanLogRecoveryTest.invalidNestedActionsAndHistoryPreserveTheWholeOriginalBook`。
