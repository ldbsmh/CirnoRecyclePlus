# R2.3：运行版本识别与杀进程路径审计

## current.log 证据（2026-12-15）

日志中出现 18 次 `进程移除解冻清理 ... result=WRITE_ACCEPTED`，同时出现 28 次 `SIGKILL(quiet)` 与 43 次 RekernelX 的 signal 9 记录；但没有 `CIRNO_BUILD_MARKER`、`R2.3_KILL_HOOK`、`进程移除跳过解冻` 或 `cgroup 内核状态已确认`。

R2.2 源码中，`SendSignalHook` 和 `SendSignalQuietHook` 已调用 `removeProcessRecordWithoutThawIfCurrent`；该方法传入 `thawOnRemoval=false`，而 `ProcessRemoveHook` 的 AMS 移除回调也传入 false。因此，日志中的旧式 `进程移除解冻清理` 与当前源码路径不一致。最合理的待验证假设是设备运行的不是该源码对应构建，或日志来自另一进程/旧版本；仅凭现有日志不能确认是哪一种。

## R2.3 修改

- `HookInit.onSystemServerStarting` 输出唯一构建标记 `CIRNO_BUILD_MARKER=R2.3-20261215-A`，同时写入 Xposed 日志和模块文件日志。
- SIGKILL / SIGKILL(quiet) Hook 命中时，无论目标进程是否 frozen，都输出 `R2.3_KILL_HOOK`，用于确认具体 Hook 已加载。
- AMS `ProcessList.removeProcessNameLocked` Hook 命中时输出 `R2.3_PROCESS_REMOVE_HOOK`。
- 应用版本同步为 `2.2-beta` / versionCode `21`；Magisk 模块版本同步为 `v2.2-beta` / `22000`。

## 真机验收

1. 重启 System Server 或按模块加载流程重启设备后，确认 `CIRNO_BUILD_MARKER=R2.3-20261215-A version=2.2-beta versionCode=21`。
2. 触发一次 SIGKILL，确认 `R2.3_KILL_HOOK path=SIGKILL` 或 `SIGKILL_QUIET`。
3. 进程处于 frozen 时被杀，预期出现 `进程移除跳过解冻`，不应出现同一 PID 的 `进程移除解冻清理 ... WRITE_ACCEPTED`。
4. 若构建标记存在但仍出现旧式清理日志，需根据同一时间戳、PID 和调用路径继续定位未覆盖的显式移除调用；不要先修改 cgroup 冻结策略。

## 验证限制

本轮仅完成源码静态检查与打包。未完成 Gradle 编译、单元测试或真机验证；不得将本版本视为已通过构建。
