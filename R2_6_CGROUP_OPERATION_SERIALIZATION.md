# R2.6：同一进程 cgroup 操作串行化

## 背景

R2.5 的 `operationToken` 只能让旧的异步核验任务失效，不能保证底层 cgroup 写入本身有序。普通冻结路径持有 `FreezerService.LOCK`，而 Activity/WMS 快速解冻路径为避免 ABBA 死锁刻意不拿该锁，因此两条路径可能并发调用 `FrozenRW.freeze()` / `FrozenRW.thaw()`。

竞态示例：

1. 线程 A 取得 FREEZE token 后暂停；
2. 线程 B 提交 THAW；
3. 线程 A 恢复并在 B 之后提交 FREEZE；
4. Java 标记可能已经显示解冻，但内核最后收到的请求却是冻结。

## R2.6 修改

`FrozenRW.writeForRecord()` 现在以同一个 `ProcessRecord` 对象为监视器，串行化：

- PID / death 状态读取；
- `/proc/<pid>/stat` starttime 身份复核；
- operation token 分配；
- `cgroup.freeze` 写入；
- 异步核验任务排队。

锁内不等待 `cgroup.events`，不执行 Binder 调用。核验仍由 `FreezerHandler` 异步完成。新增日志 `cgroup 状态请求已提交`，输出操作类型、UID、PID、序号。

## 边界与风险

- 该锁只协调共享同一个 `ProcessRecord` 包装对象的调用；如果未来引入多个包装对象指向同一个底层 AMS ProcessRecord，必须统一记录实例或改用按底层对象身份的锁表。
- 它不能消除 `/proc` 身份检查与内核写入之间由 PID 生命周期变化造成的极窄竞态；严格解决需要内核侧 pidfd / cgroup 引用能力，当前用户态接口未提供。
- cgroup 写入仍是异步请求；`WRITE_ACCEPTED` 不代表 THAWED/FROZEN，必须观察后续 `cgroup.events` 确认日志。
- 未改变 Binder 同步/异步事务分类、3 秒唤醒窗口和 250ms 节流策略。

## 真机验收

1. 启动日志必须出现 `CIRNO_BUILD_MARKER=R2.6-20261215-D`。
2. 同一 PID 高频交替触发自动冻结与 Activity resume 快速解冻。
3. 对同一 UID/PID，按 `seq` 检查 FREEZE/THAW 请求顺序；最后一个请求应与最终用户可见状态一致。
4. 请求后应出现匹配的 `cgroup 内核状态已确认`，或明确的 `未匹配/终止` 日志。
5. 复测微信多进程、Telegram isolated process、前后台快速切换和进程死亡重建。

## 构建状态

本次仅完成源码修改与静态检查；尚未在 JDK 25 + Android SDK 36 / 37 环境执行 Gradle 单测和 APK 构建。
