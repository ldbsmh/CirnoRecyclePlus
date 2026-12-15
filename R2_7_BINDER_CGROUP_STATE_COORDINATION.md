# R2.7：Binder / cgroup 状态协调与旧操作失效

## 基线日志（current (6).log）

- 设备实际加载：`R2.5-20261215-C`，APK `2.4-beta` / versionCode `23`。
- `cgroup 内核状态已确认`：146 条，FREEZE 75 条、THAW 71 条，均为 attempt=1。
- ReKernel-X Binder 唤醒派发：2 条，均为 SYNC；目标 UID/PID 对应的 THAW 内核确认紧随其后。
- 本日志没有 R2.6 构建标记，也没有 R2.6 `seq` 请求日志。因此它证明 R2.5 的内核确认和 Binder 唤醒链路已运行，不证明 R2.6 的 ProcessRecord 写入串行化已上机。

## R2.7 发现的问题

R2.6 已串行化同一个 ProcessRecord 对象上的 cgroup 写入，但 Java `frozen` 标记在 `WRITE_ACCEPTED` 后就会提前更新。若 THAW 请求已写入但 `cgroup.events` 尚未确认，后续 Binder 事件只看 `frozen` 标记可能误认为目标已完全解冻；同时，自动冻结计时器可能在确认窗口结束前提交反向 FREEZE。

此外，进程记录移除时，旧的延迟核验任务需要显式失效，不能只依赖 PID starttime 在稍后读取时碰巧发现 PID 已变化。

## R2.7 修改

1. 新增纯 Java `FreezerOperationState`，分离最新请求状态、最后一次内核确认状态、请求序号和核验 pending 状态。
2. 只有当前序号且方向匹配的 `cgroup.events` 观察值，才能登记为本次操作的内核确认。
3. 核验读取前后检查操作序号；旧任务在新操作提交后丢弃。确认由状态账本再次原子校验。
4. THAW 未确认或 THAW 写入失败且此前内核状态为 FROZEN 时，`needsKernelThaw()` 保持为 true。
5. Binder / 网络唤醒识别“冻结或待确认解冻”状态；再次唤醒可以重新提交 THAW，而不是把 Java 标记已清除当作内核已解冻。
6. reconcile 周期性重试未确认 THAW；自动冻结路径遇到待确认 THAW 时跳过，防止反向 FREEZE 覆盖。
7. ProcessRecord 从进程表移除或被新 PID 替换时，递增序号并清空账本，使旧核验任务失效；解冻遇到 `PROCESS_GONE` / `IDENTITY_MISMATCH` 时按旧进程身份终止处理并清理账本，避免对复用 PID 重试。
8. 不在 AMS/WMS 调用线程等待 cgroup.events；不改变 Binder 驱动 ioctl，不改变同步/异步事务分类、3 秒窗口和 250ms 节流。

## 关键语义

- `WRITE_ACCEPTED`：cgroup 写入接口未报告错误。
- `THAWED` / `FROZEN`：当前操作序号对应的 `cgroup.events` 已确认目标状态。
- `needsKernelThaw`：当前最新请求为 THAW 但尚未得到 THAWED 确认，或最近一次内核确认仍为 FROZEN。
- 核验耗尽不会伪造成功；待解冻状态保留，交给后续 Binder 事件或 2 秒 reconcile 再尝试。

## 回归测试

新增 `FreezerOperationStateTest`，覆盖旧序号拒绝、THAW pending、THAW 确认、THAW 写入失败保留冻结证据、进程移除失效和 FREEZE 不误判为待解冻。

## 真机验收

1. 必须出现 `CIRNO_BUILD_MARKER=R2.7-20261215-E`。
2. 每条 `cgroup 内核状态已确认` 必须带 `seq`，并且 seq 与对应请求一致。
3. 快速交替 Binder 唤醒 / Activity resume / 自动冻结时，旧 seq 应出现丢弃日志，不得确认新操作。
4. THAW 未确认时应出现待解冻识别或 reconcile 重试；在确认 THAWED 前不得为同一 PID 提交反向 FREEZE。
5. 进程退出 / PID 替换后，不得再出现旧记录核验成功日志。
6. 复测主进程、多进程、isolated UID、连续前后台切换和进程快速重建。

## 构建状态

本轮完成源码修改、纯 Java 状态账本编译和静态检查。完整 Android Gradle 单测及 APK 构建仍需 JDK 25、Android SDK 36/37 和可用的 Gradle 9.3.1 环境。
