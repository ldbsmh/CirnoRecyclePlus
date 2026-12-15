# R2.5：Binder 目标进程身份与 UID 协调

## 本轮日志边界

本轮检查的 `current.log` 共 539 行，时间为 2026-12-15 18:40:30—18:52:18。日志显示设备 SDK 37；出现 7 次 `内核Binder(SYNC)`、18 次 `进程移除解冻清理`、28 次 `SIGKILL(quiet)` 和 43 次 RekernelX signal 9 记录。

但日志没有 `CIRNO_BUILD_MARKER`、`cgroup 内核状态已确认` 或 `进程移除跳过解冻`。因此它不能证明设备运行的是 R2.4；不能用这些旧日志评判 R2.4 Binder 策略是否生效。18 次旧式解冻清理与 R2.4 源码预期不一致，应先通过新构建标记确认实际加载版本。

## 发现的问题

1. ReKernel-X Binder 回调本身提供 `targetPid`，旧实现却丢弃该字段，只按 `targetUid` 查找 AppRecord。
2. 对 isolated process，运行 UID 可能与 `ApplicationInfo.uid` 不同。直接用运行 UID 查 `AppService.getByUid()` 可能找不到所属应用，导致 Binder 唤醒漏处理。
3. R2.4 的 250ms 节流仅对 `hasFrozenState == false` 生效。cgroup 解冻是异步请求，Java frozen 标记在过渡期可能仍为 true；高频事件会绕过节流，重复进入 FreezerService / 重复写 cgroup。

## R2.5 修改

- ReKernel-X 回调保留 `targetPid`、`fromUid`、`fromPid`，并将事件投递到 ReKernel handler 后处理。
- `targetPid > 0` 时，通过 AMS 当前 PID 记录确认该 PID 仍被跟踪；找不到记录或 UID 身份不匹配时丢弃过期事件。
- 兼容内核事件上报运行 UID 或所属应用 UID两种情况；通过当前 ProcessRecord 的 `runningUid` 与 `applicationInfo.uid` 将事件映射到所属应用 UID。
- 旧 ReKernel 文本协议没有可靠 PID 时继续使用原 UID 入口，不改变兼容路径。
- 250ms 最小处理间隔现在也覆盖 Java 标记仍冻结的过渡期。首次唤醒仍立即执行；写入失败或状态未改变时，250ms 后仍可重试，不会每条 Binder 事务都重复写入。
- 新增纯函数测试覆盖 isolated UID 映射、PID 过期 / 复用拒绝、旧协议兼容，以及冻结过渡期节流。

## 不变更的部分

- 不屏蔽同步 Binder，不修改 Binder ioctl 或内核驱动。
- 普通异步 oneway 仍忽略，`free_buffer_full` 例外保留。
- 唤醒窗口仍为 3000ms；首次唤醒不受节流。
- 不把 `WRITE_ACCEPTED` 误认为内核已经完成 thaw；内核状态核验仍只做异步诊断，不在 Binder 回调或 AMS/WMS 锁内轮询 `cgroup.events`。

## 验收日志

新构建应首先出现 `CIRNO_BUILD_MARKER=R2.5-20261215-C`。ReKernel-X 事件日志应包含 `eventUid`、`appUid`、`targetPid` 和 `frozenBefore`。对过期 PID 应出现 `PROCESS_NOT_TRACKED` 或 `PID 身份不匹配`，而不是解冻错误 UID。高频 Binder 事务在冻结过渡期应约每 250ms 最多派发一次解冻请求。

## 构建状态

本轮完成源码修改和静态检查；JUnit、Android Debug / Release 构建仍需在 JDK 25、Android SDK 36 和可用 Gradle 9.3.1 环境执行。当前用户日志来自 SDK 37 设备，需特别确认目标 ROM 与实际编译 SDK 的兼容性。
