# R2.2：内核状态核验与运行版本识别

## 1. current.log 结论（2026-12-15 18:40:30—18:52:18）

日志共 539 行，关键统计：

- `进程移除解冻清理`：18 次
- `进程移除跳过解冻`：0 次
- `SIGKILL(quiet)`：28 次
- RekernelX `冻结进程收到信号 9`：43 次
- 明确的 cgroup 冻结 / 解冻写入失败：0 次
- PID 身份不匹配：0 次

本日志没有 `CIRNO_R2_2_BUILD_MARKER`（该标记在本轮新增），也没有 R2.1 源码预期的 `进程移除跳过解冻`。因此本日志不能证明 R2.1 的跳过解冻补丁已实际运行。最可能的解释是设备上运行的 APK 与提供的 R2.1 源码不是同一构建；在安装本轮构建并看到启动标记前，不应将这 18 次旧日志归因于 R2.1 当前源码。

`SIGKILL` 与 RekernelX 信号 9 同时出现，符合被杀进程被冻结时收到 SIGKILL 的场景；日志本身不能证明是 cgroup 解冻写入导致了杀进程，也不能证明内核实际完成了解冻。

## 2. R2.2 修改

### FrozenRW.java

- 抽取统一的进程 cgroup 路径生成逻辑，写入和读取共用同一路径。
- 新增 `cgroup.events` 的 `frozen 0/1` 解析。
- cgroup 写入成功后，不阻塞调用线程；在 Freezer 专用 Handler 上按 80ms、220ms、500ms 做最多三次只读核验。
- 每次核验重新检查 `/proc/<pid>/stat` starttime，防止 PID 复用误读。
- 仅输出“内核状态已确认 / 未匹配 / 核验不可用”，暂不自动修改 Java frozen 标记，避免在尚未验证设备 cgroup 布局前引入自动状态反转。
- 仅记录核验结果，不等待内核状态，不在 AMS/WMS 持锁路径进行轮询。

### ProcessRecord.java

- 增加每个 ProcessRecord 的 freezer 操作序号。
- 若同一进程在旧核验完成前发生了新冻结 / 解冻操作，旧核验任务自动失效，避免将新状态误报为旧操作失败。

### ProcessService.java

- 新增 `CIRNO_R2_2_BUILD_MARKER` 启动日志，便于确认设备实际加载的是本轮源码构建。

### SendSignalHook.java / SendSignalQuietHook.java

- 统一注释：SIGKILL 路径只清理模块记录，不执行额外 cgroup 解冻。

### 测试

- 新增 `FreezerKernelStateParserTest`，覆盖 frozen=1、frozen=0、缺字段、非法字段和 null 输入。

## 3. 安全边界

`WRITE_ACCEPTED` 仍然只表示写入没有报告错误。新增核验是异步只读诊断，不会把异步状态请求伪装成内核已完成，也不会在 AMS/WMS 锁内等待。

如果 `cgroup.events` 不存在、权限不足或不含 `frozen` 字段，日志会报告 `UNKNOWN`；这不等于冻结失败。下一阶段需用真机日志确认设备实际 cgroup 路径及 `cgroup.events` 可读性，再决定是否让核验结果参与状态修复。

## 4. 构建状态

本轮仅完成源码修改和静态检查。当前执行环境仍缺少项目要求的 JDK 25 / Android SDK 36，且 Gradle 9.3.1 wrapper 下载受 DNS 网络限制；单元测试、Debug/Release 构建均未完成，不得视为编译通过。
