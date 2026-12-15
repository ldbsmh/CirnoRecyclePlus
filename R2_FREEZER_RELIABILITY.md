# R2 冻结/解冻可靠性修复记录

基线：用户上传的 `CirnoRecyclePlus-main.zip`（版本 `2.1-beta`）。

## 本次修改

1. `FrozenRW` 增加 `OperationResult`：`WRITE_ACCEPTED`、`PROCESS_GONE`、`IDENTITY_UNAVAILABLE`、`IDENTITY_MISMATCH`、`WRITE_FAILED`。
2. 冻结和解冻操作统一接收 `ProcessRecord`，使用该记录的 PID、UID 和 `/proc/<pid>/stat` 第 22 列 starttime 做生命周期校验；不再保留可绕过身份校验的公开 `(uid,pid)` 冻结/解冻入口。
3. `FreezerService` 的自动冻结、手动冻结、整应用解冻、单进程解冻、规则同步解冻和快速临时解冻全部走统一操作层。
4. 解冻失败、身份不明或 PID 不匹配时保留 `ProcessRecord.frozen`，记录原因；只有写入被接受或确认进程已退出时才清理记录状态。
5. 整应用解冻后重新计算“全部存活进程是否冻结”，避免所有进程仍冻结时错误上报 UID 已解冻。
6. 快速解冻路径继续保持不获取 Freezer 全局锁、不等待内核状态的特性；失败状态交给后续对齐流程，且不再无条件执行正常的解冻后冻结调度。
7. `ProcessService` 的旧进程替换和移除清理改用带 starttime 校验的 `ProcessRecord` 操作，避免仅凭旧 PID 写入可能已被复用的 cgroup 路径。
8. 手动解冻 API 只有在操作成功后才返回成功；应用整体解冻若仍有进程保持冻结，会明确返回未完成。
9. 新增 `FreezerIdentityGuardTest`，覆盖匹配、PID 复用、进程消失、身份不可用四种判定。

## 结果语义与限制

`WRITE_ACCEPTED` 仅表示 cgroup 文件写入未报告错误，不等于内核已经完成异步冻结/解冻。当前版本没有在系统关键锁路径同步等待 `cgroup.events`，这是刻意保留的死锁规避约束。后续应在 Freezer 工作线程增加 `cgroup.events` 异步核对及重试，而不是在 AMS/WMS 锁内等待。

`ProcessRecord.getStartTime()` 保留惰性读取，避免在进程管理 Hook 构造记录时同步读取 `/proc`，从而把文件 I/O 引入 AMS 热路径。第一次实际冻结/解冻操作会捕获并再次核对 starttime。已经冻结过的记录会保留其缓存身份。

## 验证状态

- 已完成源码级调用点检查：所有 `FreezerRW` 冻结/解冻业务调用均改为 `ProcessRecord` 入口。
- 新增 JVM 单元测试源文件。
- 未能执行 Gradle 单元测试或 APK 构建：当前执行环境为 JDK 21，无配置 Android SDK；Gradle Wrapper 需要下载 Gradle 9.3.1，但网络 DNS 不可用（`UnknownHostException: services.gradle.org`）。因此不能宣称编译或测试通过。
- 必须在配置 JDK 25、Android SDK 36 的构建环境运行 `:app:testDebugUnitTest`、`:app:assembleDebug` 和 `:app:assembleRelease`，再进行 Android 17 AOSP 系 ROM 真机验证。
