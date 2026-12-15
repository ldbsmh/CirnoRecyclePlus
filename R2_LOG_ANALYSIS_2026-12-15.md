# R2 真机日志分析与下一步修正（2026-12-15）

## 日志范围

用户提供的 `current.log`：2026-12-15 18:46:20—18:52:18。

## 关键观察

1. 18:48:03、18:48:38、18:49:39 出现微信主进程及多个子进程被取消管理，路径为 `SIGKILL(quiet)`。
2. 在这些移除事件前后，旧版本出现 `进程移除解冻清理 ... result=WRITE_ACCEPTED`，随后 RekernelX 记录对应 PID 收到 signal 9。
3. `WRITE_ACCEPTED` 只代表 cgroup 文件写入没有报告错误，不等于内核已经确认冻结状态切换完成。
4. `SIGKILL(quiet)` 是主动杀进程路径。仅凭这份日志，不能把 signal 9 解释为解冻失败导致的崩溃；日志也没有给出 `WRITE_FAILED`、PID 身份不匹配等证据。

## 源码核对发现

旧版 `SendSignalQuietHook` 和 `SendSignalHook` 调用 `removeProcessRecordWithoutThawIfCurrent()`，但 `ProcessService` 的内部移除函数没有真正区分“需要解冻”和“不需要解冻”，只要记录仍标记为 frozen 就会调用 `FrozenRW.thaw()`。因此方法名/注释与实际行为不一致。

## 本轮修正

- `removeProcessRecordWithoutThaw()` 与 `removeProcessRecordWithoutThawIfCurrent()` 显式传入 `thawOnRemoval=false`。
- AMS 的 `removeProcessRecordIfCurrent()` 进程退出清理也传入 `false`。
- 仅显式管理记录移除的 `removeProcessRecord(...)` 保留原有解冻清理行为。
- 对仍标记 frozen、但处于进程退出/SIGKILL 路径的记录，记录 `进程移除跳过解冻 ... reason=PROCESS_EXIT_OR_KILL`，不再写 `cgroup.freeze=0`。
- 保留原有 PID/starttime 身份校验、锁外 I/O 和应用冻结状态上报逻辑。

## 真机验收重点

再次复现微信等多进程应用被清理时，应看到：

- `SIGKILL(quiet)` 或 `SIGKILL` 的移除路径；
- 对应冻结记录出现 `进程移除跳过解冻 ... reason=PROCESS_EXIT_OR_KILL`；
- 同一 PID 不再出现由该移除路径触发的 `进程移除解冻清理 ... WRITE_ACCEPTED`；
- 进程重新启动后能正常进入前台，且没有遗留的 UID frozen 上报状态。

如果出现 `进程移除解冻清理`，应确认它来自显式管理记录移除，而不是 SIGKILL/进程死亡回调。

## 验证限制

本轮尝试执行 `:app:testDebugUnitTest`，但 Gradle Wrapper 需要下载 Gradle 9.3.1，当前环境 DNS 无法解析 `services.gradle.org`，任务在 Gradle 启动前失败。因此本轮没有完成编译、单元测试或 APK 构建，不能宣称构建通过。
