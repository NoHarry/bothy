# 工具和环境经验

累积的关于工具、IDE、CI/CD 和环境配置的经验。
在底部追加新条目。永不删除现有条目。

## 格式

- **日期**：YYYY-MM-DD
- **来源**：这是在哪里发现的（例如：`harness/trace/2026-02-01-ci-fix.md`）
- **工具/环境**：什么工具或环境组件
- **经验**：学到了什么
- **变通方法**：如果有的话，如何绕过问题

---

<!-- 示例条目：

### [2026-02-01] Node.js 20 破坏旧版加密

- **来源**：`harness/trace/2026-02-01-ci-fix.md`
- **工具/环境**：Node.js 20 + 旧版认证库
- **经验**：Node 20 中的 OpenSSL 3.0 默认禁用旧版算法
- **变通方法**：设置 NODE_OPTIONS=--openssl-legacy-provider 或升级认证库

-->
### [2026-11-17] Isolate SDK output during composite validation

- **ID**: mem-2026-11-17-001
- **Type**: procedural
- **Scope**: project
- **Status**: active
- **Confidence**: high
- **Evidence**: `harness/trace/2026-11-17-log-as-source.md`; `workspace/apps/android/settings.gradle.kts`.
- **工具/环境**：Gradle SDK gates and host includeBuild validation.
- **经验**：Two builds that reference the same physical SDK tree also share its classes, jars, generated API and test output. Parallel tasks can consume or replace each other's outputs, producing misleading failures even when their host trees differ.
- **变通方法**：Run them sequentially, or point each host validation at its own SDK worktree fixed to the reviewed commit. Keep each measured source tree unchanged until its build exits; separate independent review probes from author gates.
