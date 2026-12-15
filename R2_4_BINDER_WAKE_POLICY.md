# R2.4：Binder 唤醒策略收敛

## 修改目标

本阶段只调整 Cirno 收到 Binder 事件后的「临时解冻/延长解冻窗口」策略，不修改 Linux Binder 驱动、Binder ioctl、ReKernel-X 内核模块或 cgroup 冻结实现。

## 当前策略问题

- ReKernel-X 与旧 ReKernel 通道原先都对每条同步 Binder 事件直接调用 `temporaryUnfreezeIfNeed`。
- 应用已经解冻、也不处于此前唤醒窗口时，普通 Binder 流量仍会进入 FreezerService 并安排新的冻结消息，造成无效锁竞争和调度噪声。
- 高频事务可能重复触发同一 UID 的唤醒路径。

## R2.4 策略

1. 同步 Binder 事务继续支持唤醒。
2. 普通异步 oneway 事务继续忽略；`free_buffer_full` 例外保留。
3. UID 有进程冻结、应用冻结标记或系统已上报冻结状态时，Binder 事件立即放行，不受节流限制。
4. 首次解冻后进入 3000ms Binder 唤醒窗口；窗口内的后续事务以 250ms 最小间隔延长窗口，避免每条事务都触发 FreezerService。
5. UID 已解冻且不在唤醒窗口时，普通 Binder 事件直接忽略。
6. ReKernel-X 与旧 ReKernel 回退通道共用同一策略，避免两条通道行为分叉。

## 不在本阶段做的事

- 不屏蔽同步 Binder。
- 不把所有异步 Binder 都作为唤醒条件。
- 不改 3000ms 窗口长度。
- 不改 Binder 驱动冻结 ioctl 或内核侧策略。
- 不在 Binder 回调线程执行 cgroup.events 轮询。

## 回归测试

`BinderWakePolicyTest` 覆盖同步 / 异步事件分类、free_buffer_full 例外、首次冻结立即唤醒、非冻结 UID 忽略、250ms 节流、冻结状态绕过节流、唤醒窗口过期。

## 真机验收

- 冻结应用收到同步 Binder：必须立即解冻。
- 普通 oneway Binder：不应触发解冻。
- `free_buffer_full`：应保留唤醒行为。
- 应用已经解冻且不在 3 秒窗口内：普通 Binder 不应产生 `Binder 唤醒已处理` 日志。
- 高频同步 Binder：同一 UID 的处理频率不应高于约每 250ms 一次（冻结状态下的首次紧急唤醒除外）。
- 频繁交互期间应用不应因过早重新冻结出现 Binder 超时、启动卡顿或 ANR。

## 构建状态

源码阶段性修改已完成；需要 JDK 25、Android SDK 36 和可用的 Gradle 9.3.1 环境执行 `:app:testDebugUnitTest`、`assembleDebug`、`assembleRelease`。未完成构建前不得视为可发布版本。
