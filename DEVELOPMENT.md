# Cirno Recycle+ 开发文档

> 写给接手二次开发的人：项目怎么跑起来、代码怎么组织、改功能要动哪里、发布怎么走。
>
> 版本基准：**v2.9-beta（本地 fork，已合并上游 v2.2）**（`versionCode=28`）· Android 12–16 · LSPosed（libxposed API 101）
> 上游：[Freezer-Team/Cirno](https://github.com/Freezer-Team/Cirno) · 协议：GPL-3.0
>
> 阅读顺序建议：第 1 章了解全貌 → 第 2–4 章能改 hook → 第 5–9 章能动冻结 / 配置 / 内存 →
> 第 11–14 章动 UI 和模块脚本 → 第 15–16 章构建与发布。

---

## 1. 架构总览

```
┌──────────────────────────── 手机 ────────────────────────────┐
│                                                              │
│  system_server（LSPosed 注入本模块）                          │
│  └─ HookInit.onSystemServerStarting                          │
│     └─ AndroidHooks.start(classLoader)                       │
│        ├─ 各类 MethodHook（AMS / WMS / 音频 / 定位 / 输入法…） │
│        ├─ AppService     （AppRecord 注册表）                 │
│        ├─ FreezerService （冻结 / 解冻 / 状态上报）            │
│        ├─ MemoryService  （PSI / memory.reclaim / compact）   │
│        ├─ RuntimeStateService（状态文件 + 手动操作通道）       │
│        └─ ConfigFileObserver + mtime 兜底（热重载配置）        │
│                                                              │
│  /data/misc/CirnoRecycle/          ← 两个进程之间唯一的通道    │
│     ├─ GlobalSettings.json         （全局 + memory 配置）      │
│     ├─ ApplicationSettings.json    （白名单 + 逐应用选项）     │
│     ├─ RuntimeState.json           （system_server → App）    │
│     ├─ RuntimeActions.json         （App → system_server）    │
│     └─ log/current.log, last.log                             │
│                                                              │
│  App 进程（com.flyingr.cirnorecycle，Compose UI）             │
│     ├─ MainActivity  → 首页 / 软件列表 / 设置                 │
│     ├─ ApplicationActivity → 应用面板                         │
│     ├─ MemoryActivity → 内存相关设置（旧入口，已并入设置页）   │
│     ├─ RuntimeClient（读状态 / 写操作，走 root + SuFile）      │
│     ├─ AppOptionsStore / ConfigWriter（写配置，单线程队列）    │
│     └─ AnnouncementChecker / UpdateChecker（网络）            │
└──────────────────────────────────────────────────────────────┘
```

三个关键约束，写代码时反复会碰到：

1. **模块逻辑跑在 system_server**：改了 hook / 冻结 / 内存逻辑，必须重启设备（或让 LSPosed 重新注入）才生效；
   改了 App 界面只需重装 APK。
2. **两个进程不共享内存**：跨进程只能通过 `/data/misc/CirnoRecycle` 下的 JSON 文件 + root 读写。
3. **配置文件随时可能被另一个进程改**：读要容错、写要原子替换、两边各自有锁。

---

## 2. 目录结构

```
app/src/main/java/nep/timeline/cirno/
├── HookInit.java              libxposed 入口（XposedModule）
├── AndroidHooks 不在根目录    → master/AndroidHooks.java（所有 hook 的注册表）
├── GlobalVars.java            配置目录常量 + 两个配置对象 + configCorrupted
├── CommonConstants.java       内置白名单 whiteApps / Google 全家桶
├── ApplicationActivity.kt     App：应用面板 Activity
├── MainActivity.kt            App：主界面（CirnoTheme → AnnouncementHost → MainScreen）
├── MemoryActivity.kt          App：旧的内存设置 Activity（兼容保留）
├── CirnoApp.kt                Application：AppPrefs.init / 日志 / 初始化
│
├── configs/                   配置读写
│   ├── ConfigManager.java     单例门面（配置 JSON 实例）
│   ├── ConfigManagerJson.java Gson 读写 + 锁 + mtime 兜底 + 损坏保护
│   ├── ConfigFileObserver.java FileObserver（变更 → 主线程重载）
│   ├── ConfigWriter.kt        App 侧单线程写队列 + LOCK
│   └── settings/              GlobalSettings / ApplicationSettings / AppOptions
│   └── checkers/AppConfigs.java  只读判断（白名单 / 允许冻结 / 允许回收…）
│
├── entity/                    AppRecord（一应用一记录）、AppState（可见性/音频/定位…）、PendingIntentKey
├── services/                  AppService（注册表）、FreezerService（核心）、BinderService、
│                              NetworkSpeedMonitor、NetworkManagementService、ActivityManagerService、…
├── threads/                   Handlers（各业务 Looper/Handler）、FreezerHandler、FreezerMessageHandler
├── handlers/                  Audio/Location/Overlay/Recording 四个状态处理器（被 hook 调用）
├── hooks/android/…            实际 hook 实现（activity / window / audio / anr / binder / broadcast /
│                              credentials / location / optimizer / process / recorder / signal / vpn …）
├── framework/MethodHook.java  hook 基类（目标类/方法/参数 + 版本守卫 + 错误处理）
├── reflect/                   CakeHooker（hook 封装）、CakeReflection（反射找类/方法/字段）
├── master/AndroidHooks.java   启动 + hook 注册顺序
├── memory/                    内存回收子系统（MemoryService / PsiMonitor / CgroupMemory /
│                              CompactHelper / ForegroundGuard / WatermarkGate / ProcessReaper / ScreenState）
├── netlink/                   sock_diag netlink 客户端（网络状态）
├── runtime/                   运行时状态通道（RuntimeState / AppRuntimeState / ProcessRuntimeState /
│                              RuntimeAction(s) / RuntimeFiles / RuntimeStateService）
├── utils/                     各种 Guard + 工具（PKGUtils / SystemAppGuard / FilePickerGuard /
│                              NetworkProxyGuard / InputMethodData / AutofillData / CredentialData /
│                              PushUtils / PushChannelGuard / RWUtils / ProcessStat / …）
├── virtuals/                  反射出来的系统对象包装（ProcessRecord / ActivityRecord / BroadcastRecord…）
│
├── client/                    App 侧网络与存储（AnnouncementChecker / UpdateChecker / RuntimeClient /
│                              AppOptionsStore / AppPrefs / AppIconCache / BackgroundStore /
│                              ConfigBackup / MilletControl / OnlineGalleryRepository / Sha256 / ProcessCatalog）
├── screen/                    Compose 界面（MainScreen / HomeScreen / MemoryScreen / AppSettingsSheet /
│                              SettingsCards / AnnouncementHost / ApplicationScreen / AboutScreen / …）
└── ui/                        主题（Theme.kt）、背景（Background.kt）
```

模块（Magisk/KernelSU）部分：

```
module/
├── module.prop          模块信息（version / versionCode / updateJson）
├── customize.sh         刷入时：检查环境、安装 APK、按需处理 millet
├── service.sh           开机后：补装 APK、修权限、跑 millet boot、打日志
├── post-fs-data.sh      开机早期：建配置目录 + SELinux 上下文、尽早处理 millet
├── sepolicy.rule         最小 execmem 规则（system_server / zygote），兜底 root 管理器隐藏 SELinux 修改导致的策略丢失
├── uninstall.sh         卸载：恢复 millet、卸载 APK
├── action.sh            Magisk 模块页「操作」按钮
└── millet_ctl.sh        小米 millet 兼容控制（状态机 + 属性备份 + 可选 overlay）
```

`module-coloros17-ota/` 是 ColorOS 17 更新禁用模块的历史源码，**已冻结在 v1.4.1，不再更新或发布**；
源码保留在仓库与源码归档中，但新版 Release 不再构建或上传该模块的独立 zip（除非用户明确要求）。

---

## 3. 启动流程

```java
// HookInit.java
public class HookInit extends XposedModule {
    @Override public void onModuleLoaded(ModuleLoadedParam param) {
        XposedInstance.setModule(this);
        CakeHooker.setXposedModule(this);      // 之后所有 hook 都通过它
    }

    @Override public void onSystemServerStarting(SystemServerStartingParam param) {
        CakeHooker.setHostClassLoader(param.getClassLoader());   // system_server 的 ClassLoader
        // 轮转日志：current.log → last.log
        AndroidHooks.start(param.getClassLoader());
    }
}
```

`master/AndroidHooks.start()` 里的**顺序是有语义的**，不要随意重排：

1. `ConfigFileObserver.startWatching()` —— 先保证配置能被热重载；
2. 缓存 / ANR / 信号 / 音频 / 定位 / 输入法 / 自动填充 / 网络 / 闹钟 / 广播 / WakeLock /
   Activity / 进程 / Binder / 录音 / VPN / 悬浮窗 / PendingIntent 各 hook；
3. **`ActivityStatsHook` 必须在 `ActivityLaunchThawHook` 之前**：后者依赖前者维护的
   token → AppRecord 映射；
4. `BinderService.start()`（ReKernel 通道）；
5. `MemoryService.start()`（内存回收线程）；
6. `RuntimeStateService.start()`（状态文件 + 手动操作）；
7. `InputMethodData.initFromSettingsWithRetry()`（开机兜底当前输入法，避免开机即冻输入法）。

---

## 4. Hook 框架

### 4.1 基类

```java
public class ExampleHook extends MethodHook {
    public ExampleHook(ClassLoader classLoader) { super(classLoader); }   // 构造即安装

    @Override public String getTargetClass()  { return "com.android.server.am.ActivityManagerService"; }
    @Override public String getTargetMethod() { return "someMethod"; }    // null = 构造函数
    @Override public Object[] getTargetParam(){ return new Object[]{ String.class, int.class }; }
    @Override public int getMinVersion()      { return Build.VERSION_CODES.TIRAMISU; } // 可选，-1 = 全版本
    @Override public boolean isIgnoreError()  { return true; }            // 可选：失败不刷错误日志
    @Override public CakeHooker.Callback getTargetHook() { return new CakeHooker.Callback() { … }; }
}
```

- 找方法 / 构造 / 字段用 `CakeReflection`（`findClass`、`findMethod`、`getObjectField`…）；
- 三种回调形式：
  - `hookBefore(executable, cb)`：`cb.returnAndSkip(result)` 可跳过原方法；
  - `hookAfter(executable, cb)`：改 `AfterHookCallback.result` 可替换返回值；
  - `hook(executable, cb)`（`ReplacementCallback`）：完全接管，自己调 `chain.proceed()`；
- `MethodHook` 构造时自动安装，异常会被 `Log.e` 捕获（`isIgnoreError()` 可静默）；
- 想临时卸载用 `unhook()`（目前很少有 hook 用到）。

### 4.2 新增一个 hook 的完整步骤

1. 在 `hooks/android/<主题>/` 下建类，继承 `MethodHook`；
2. 实现四个抽象方法，把「变更的状态」写进 `AppRecord` / `AppState`（**不要在 hook 里做重活**，
   需要延后 / 慢操作就 `Handlers.xxx.post` 或 `FreezerHandler.sendFreezeMessage`）；
3. 在 `master/AndroidHooks.start()` 里 `new YourHook(classLoader);`（注意放在它依赖的 hook 之后）；
4. 目标方法签名用 `adb shell dumpsys` / AOSP 源码核对；跨版本差异用 `getMinVersion()` 或
   `Build.VERSION.SDK_INT` 分支；
5. 单元测试不好覆盖 hook，至少保证 `app:assembleRelease` 通过 + 真机看 `last.log` 里
   `xxx -> 成功Hook完毕!`。

### 4.3 线程模型（重要）

`threads/Handlers.java` 定义了所有业务 Looper：

| Handler | 用途 |
|---|---|
| `alarms` / `network` / `audio` / `location` / `overlay` / `rekernel` | 前台优先级，对应 hook 事件 |
| `memory` | 内存回收循环（后台优先级） |
| `log` / `config` / `runtime` | 日志、配置重载、状态文件写出（后台优先级） |
| `FreezerHandler.handler`（"Freezer" looper） | 所有冻结 / 解冻动作串行执行 |

约定：

- **冻结动作只在 Freezer 线程做**（`FreezerService` 内部用 `LOCK` 保护全局状态）；
- `AppState` 的布尔状态用 `volatile` + `synchronized` setter，由 hook 线程写、memory 线程读；
- 不要在 hook 回调里同步读配置 / 读文件 / 起进程，容易卡 system_server。

---

## 5. 冻结核心（FreezerService）

### 5.1 数据模型

- `services/AppService`：`uid → packageName → AppRecord` 的注册表（`ProcessAddHook` 填充）；
- `entity/AppRecord`：一个应用（包名 + userId）的静态信息 + `AppState` + 冻结标记；
- `entity/AppState`：可见性 `visible`、悬浮窗 `overlay`（两个来源求交集）、`audio`、
  `location`、`recording`、`vpn`、网络速率；
- `services/FreezerService`：冻结 / 解冻 / 进程级操作 / 状态上报的唯一入口。

### 5.2 调用链

```
hook 事件（Activity 切后台 / 音频停止 / …）
  └─ FreezerHandler.sendFreezeMessage(appRecord, delayMs)     // 同应用消息去重
       └─ FreezerMessageHandler 在 "Freezer" looper 上执行
            └─ FreezerService.freezer(appRecord)
                 ├─ isProtected() / isWhiteListed() / 选项 enabled …
                 ├─ 逐进程 cgroup.freeze = 1
                 ├─ 记录冻结时间（内存回收用）
                 ├─ updateFrozenFlag / syncReportedState（必要时 socketDestroy / 上报状态）
                 └─ 写 RuntimeState（下一个 tick）
```

解冻入口很多（Activity 启动 / 恢复任务 / service 绑定 / 广播 / PendingIntent /
ContentProvider 查询 / Binder 事务 / 媒体按钮…），都走 `FreezerService.thaw(appRecord)`。

关键方法：

| 方法 | 作用 |
|---|---|
| `freezer(appRecord)` / `thaw(appRecord)` | 应用级冻结 / 解冻（加锁） |
| `freezeProcess(processRecord)` / `thawProcess(...)` | 进程级冻结 / 解冻（手动操作用） |
| `shouldFreezeProcess(appRecord, options, processName)` | 是否允许冻这个进程（进程名规则） |
| `isMainProcess(...)` | 主进程判定（白名单应用主进程永不冻） |
| `reconcile(appRecord)` | 冻结后新起的进程补冻 / 已死进程清理 |
| `updateFrozenFlag` / `updateReportedState` / `syncReportedStateLocked` | 维护"已冻结"标记并向系统上报（影响 `socketDestroy` 等） |

- `FREEZE_HOLD_UNTIL_MS`：解冻后的一小段"保护窗口"，防止刚解冻又被立刻冻回去；
- 所有动作都在 `LOCK` 里做，**不要在持锁时调用可能回调回来的系统接口**（历史上踩过死锁）。

### 5.3 保护判定（`AppRecord.isProtected()`）

顺序很重要，新增保护规则时**插到合适位置**，不要一律往末尾塞（v2.0.3 起）：

1. **手写的「强制忽略保护规则」**（`AppConfigs.isForceFreeze`，来自
   `ApplicationSettings.extraFreezeAllowedApps` 里的 `{"包名": true}`）→ **直接放行，跳过下面全部判断**
   （连硬保护名单一起放开；只有 `SystemAppGuard.NEVER_FREEZABLE` 的 `android` 例外）；
2. 用户「强制保护」（`AppConfigs.isExtraProtected`）→ 永远保护；
3. 当前输入法（`InputMethodData`）→ 永远保护；
4. 自动填充会话（`AutofillData.hasActiveSession`）→ 会话期间保护；
5. 通行密钥会话（`CredentialData.hasActiveSession`）→ 同上；
6. Google 全家桶（`CommonConstants.isGoogleFamily`）→ 除非 `allowFreezeGoogle`，否则保护；
7. 文件选择器 / 文档提供器（`FilePickerGuard`，**纯内存判断**）→ 保护；
8. 代理 / 防火墙（`NetworkProxyGuard`）→ 保护；
9. **系统应用**（`PKGUtils.isSystemApp`，含 `/product` 兜底）→ 除非面板里打开了
   「允许冻结此系统应用」，否则保护；
10. **内置白名单**（`CommonConstants.isWhitelistApps`）→ 保护。

`AppConfigs` 提供只读判断：`isWhiteApp`、`isFreezeEnabled`、`isGoogleFreezeAllowed`、
`isSystemFreezeOption`、`isSystemFreezeAllowed`、`isBuiltinWhitelisted`、`isExtraProtected`、
`isForceFreeze`、`isReclaimAllowed`、`shouldFreezeProcess`。

**强制忽略规则只影响冻结**：回收侧（内存回收 / 清理子进程）走
`AppRecord.isProtectedForReclaim()`，它和 `isProtected()` 判断顺序相同，但**不看强制放行**，
所以系统应用 / 内置白名单 / 硬保护名单的内存不会被顺手回收掉。
`MemoryService` 与 `ProcessReaper` 必须用 `isProtectedForReclaim()`，不要再用 `isSystem()`。

> 增加新的「永远不能冻」的东西 → 加进 `utils/SystemAppGuard.HARD_BLOCKED`（必要时加前缀）；
> 真正**连强制忽略规则也放不开**的只有 `SystemAppGuard.NEVER_FREEZABLE`（目前仅 `android`），
> 加东西进去前先想清楚「用户冻住它以后还能不能救回来」。

### 5.4 锁顺序与 hook 安全约定（v2.0.3 死锁复盘，必读）

v2.0.2 及以前在真机上出现过「watchdog 68 秒、整机卡死只能强制重启」。`/data/anr` 里的形状是
三个线程互相等待同一个模块的锁：

```
AMS 锁线程     ──等──> FreezerService.LOCK   （ProcessList.removeProcessNameLocked 上的 hook）
WMS 锁线程     ──等──> FreezerService.LOCK   （ActivityRecord.setState 上的 hook）
Freezer 锁线程 ──等──> PMS / AMS             （FilePickerGuard 里 resolveActivity 的自反 binder）
```

根因是**在系统关键锁里做了会阻塞、会抢别的锁的事**。以下约定，新增 hook / 改冻结逻辑时必须遵守：

1. **hook 回调里不要做 binder / PackageManager 查询 / 文件 I/O**。
   名字带 `Locked` 的目标方法（`removeProcessNameLocked`、`handleAppDiedLocked`、
   `ActivityRecord.setState`…）几乎都在 AMS / `WindowManagerGlobalLock` 里执行。
   需要这类信息就提前在后台线程算好（参考 `FilePickerGuard.start()`），读侧只读内存。
2. **WMS 锁里只能用 `FreezerService.temporaryUnfreezeFast()`**：
   它只写 `cgroup.freeze=0`，不拿全局锁；记账 / 上报 / 重排冻结全部投递到 Freezer 线程。
   不要在这些 hook 里调 `thaw()` / `temporaryUnfreezeIfNeed()` / `updateReportedState()`。
3. **AMS 锁里的 hook 不要把记账同步做完**：`ProcessService.removeProcessRecord()` 现在只
   摘记录 + 直接解冻，`updateReportedState` / `reset` 都 post 到 `FreezerHandler.handler`。
4. `FreezerService.LOCK` 的持有者**不允许**反向调用会回 system_server 的服务
   （PMS / WMS / AMS / `RemoteCallbackList` 广播），否则就是 ABBA；需要上报就 `Handlers.*.post`。

排查同类问题的固定套路：在 `/data/anr/traces_SystemServer_WDT*` 里找「同一个模块的 hook 帧同时
出现在两个互等的线程栈里」，再看两个线程各自持有什么系统锁，就能定位到哪一次「锁内重活」。

---

## 6. 配置系统

### 6.1 文件与字段

路径：`/data/misc/CirnoRecycle/`

| 文件 | 内容 | 写入方 |
|---|---|---|
| `GlobalSettings.json` | `netlinkUnit`、`networkSpeedThresholdKbps`、`memory`（`MemorySettings`） | App（写队列） |
| `ApplicationSettings.json` | `whiteApps`（`pkg#userId`）、`appOptions`（`pkg#userId → AppOptions`）、`extraProtectedApps`（强制保护）、`extraFreezeAllowedApps`（强制忽略保护规则，map 布尔） | App（写队列） |
| `RuntimeState.json` | 见第 7 章 | system_server |
| `RuntimeActions.json` | 见第 7 章 | App |
| `foreground_guard.orig` | 前台 `memory.high` 原始值备份 | system_server |
| `millet_props.backup` / `log/millet.log` | 小米兼容备份 / 日志 | `millet_ctl.sh` |

字段定义都在 `configs/settings/` 和 `memory/MemorySettings.java`，每个字段都有注释和默认值。

### 6.2 读写协议（双方都要遵守）

**App 侧读**（`ConfigManager.readConfigSU()`）：

- 走 root + `SuFile`，读失败 / 半截 JSON 时 **保留内存里上一次的配置**，
  并置 `GlobalVars.configCorrupted = true`（界面据此锁写入、提示覆盖风险）；
- 所有读都必须 `synchronized(ConfigWriter.LOCK)`，否则可能读到写队列还没落盘的旧文件。

**App 侧写**（`ConfigWriter.submit { … }`）：

- 单线程队列 → 串行化「完整快照序列化 + 覆盖写」，避免旧快照后落盘覆盖新配置；
- 写用**临时文件 + 原子替换**（`RWUtils.writeStringToFileSUAtomic`）；
- 队列里的 block 里再 `synchronized(ConfigWriter.LOCK)`，与读互斥。

**system_server 侧读**（`ConfigManagerJson.readConfig()`）：

- 由 `ConfigFileObserver` 触发重载；某些 root 写文件方式下 FileObserver 会漏事件，
  所以 `RuntimeStateService` 每 2 秒还会调 `reloadIfChanged()` 做 **mtime 兜底**；
- 读失败同样保留旧配置，绝不把默认值写回。

### 6.3 新增一个设置项的标准流程

1. 在合适的 settings 类里加字段，**写默认值 + 注释**（默认值 = 老用户升级后的行为）；
2. 需要实时生效的读侧（冻结 / 内存）直接从 `GlobalVars.globalSettings` /
   `AppConfigs.getOptions()` 读，不要缓存副本；
3. App 侧 UI 加开关，`onCheckedChange` 里 **必须在 `ConfigWriter.submit { }` 内**修改内存对象并保存；
4. 如果是逐应用的选项：字段加到 `AppOptions`，**同时**加到 `AppOptionsValue`（Compose 快照）
   **和** `AppOptionsValue.applyTo()`（Kotlin 扩展函数）—— 漏掉 `applyTo` 的后果是
   「界面上改了、重启后变回去」（v2.0.2 修的就是这个坑）；
5. 若字段影响「保护 / 放行」判断，在 `AppConfigs` 里加一个只读方法，由 `AppRecord.isProtected()`
   或 `FreezerService` 调用；
6. 加一条单测（参考 `configs/AppOptionsLogicTest.java`：默认值 + Gson 往返 + 缺字段兼容）。

### 6.4 配置文件损坏的处理约定

- 不要「读到 null 就重置成默认值」：那会把用户还能手工修的配置冲掉；
- 界面看到 `GlobalVars.configCorrupted` 时锁住写入，提供「仍要写入（覆盖损坏的配置）」入口；
- 写入成功并读回校验后清掉标记。

### 6.5 手动编辑「强制忽略保护规则」（v2.0.3 起）

`extraFreezeAllowedApps` 是 **map 布尔**：写 `"包名": true` 才会生效，删掉或写 `false` 恢复默认保护。
key 支持 `包名#userId`（精确）和裸 `包名`（所有用户），精确项优先。

```json
{
  "whiteApps": ["com.tencent.mm#0"],
  "appOptions": { "com.miui.gallery#0": { "freezeSystemApp": true } },
  "extraProtectedApps": ["com.example.keepalive"],
  "extraFreezeAllowedApps": {
    "com.miui.gallery#0": true,
    "com.android.systemui": true
  }
}
```

- 兼容更早预览版的数组写法（数组内每项按 `true` 处理），由
  `configs/settings/ForceFreezeMapAdapter` 负责；写回统一是 map 形式；
- 命中后 `AppRecord.isProtected()` 直接返回 false，**连硬保护名单一起放开**；
  只有 `android`（system_server 自身）例外（`SystemAppGuard.NEVER_FREEZABLE`）；
- **只影响冻结**：回收 / 清理子进程走 `isProtectedForReclaim()`，不受这条放行影响；
- 改完 system_server 约 2 秒热重载；App 进程里有一份内存快照，手动改文件后不要立刻在 App 里
  改别的设置，否则内存快照会把整份文件覆盖回去（先重开 App / 面板让它重读）；
- 文件在 `/data/misc/CirnoRecycle/ApplicationSettings.json`，改坏了会被判成「配置损坏」并锁写入，
  建议先备份、写临时文件再 `cp` 覆盖（不要直接 `>` 截断）。

---

## 7. 运行时通道（RuntimeState / RuntimeActions）

### 7.1 为什么要文件

system_server 与 App 不在同一进程，模块也不能随便向普通应用暴露 binder 服务；
用 `/data/misc/CirnoRecycle` 下的两个 JSON + root 读写是最简单的方案。

### 7.2 状态（system_server → App）

`RuntimeState`（`RuntimeStateService` 每 2 秒一轮，内容不变则每 10 秒补一次心跳）：

```jsonc
{
  "version": 1,
  "bootTimeMs": 1765000000000,   // /proc/stat btime，用于丢弃上次开机的残留
  "updatedAtMs": 1765000123456,
  "lastActionSeq": 1765000100000,
  "lastActionMessage": "已冻结 com.example",
  "lastActionAtMs": 1765000100000,
  "apps": [
    {
      "packageName": "com.example", "userId": 0, "uid": 10123,
      "frozen": true, "liveProcesses": 2, "frozenProcesses": 2,
      "visible": false, "audio": false, "location": false,
      "recording": false, "vpn": false, "overlay": false,
      "memoryBytes": 104857600,          // 15 秒采样一次、量化到 1 MB
      "networkSpeedBps": 0,
      "processes": [
        { "pid": 1234, "name": "com.example", "frozen": true,
          "manuallyFrozen": false, "startTime": 88231 }
      ]
    }
  ]
}
```

要点：

- 只写「有存活进程」的应用，文件通常几 KB；
- `memoryBytes` / `networkSpeedBps` 都会量化（1 MB / 1 KB），否则内容签名每 2 秒都变，
  状态文件会被反复重写；
- 写文件用「临时文件 + rename」，App 永远读不到半个 JSON；
- App 侧 `RuntimeClient.loadState()` 会丢弃：开机时间不匹配（> 60 秒容差）、
  超过 90 秒没更新、解析失败的快照。

### 7.3 操作（App → system_server）

```jsonc
{ "bootTimeMs": 1765000000000, "seq": 1765000200000,
  "actions": [ { "type": "freezePid", "packageName": "com.example",
                 "userId": 0, "pid": 1234, "startTime": 88231 } ] }
```

- `type`：`freezeApp` / `thawApp` / `freezePid` / `thawPid`（见 `RuntimeAction`）；
- `seq` 必须单调递增：App 用 `max(now, 旧 seq + 1)`，system_server 只执行更大的批次；
- `startTime` 用于校验 pid 未被复用（来自 `/proc/<pid>/stat` 第 22 列）；
- 进程级冻结只在应用不在前台时执行；
- App 侧 `RuntimeClient.sendActions()` 会把还没执行的旧批次合并进来（2 秒内连点不会丢），
  最多保留 16 个。
- 执行结果写回 `lastActionSeq` / `lastActionMessage` / `lastActionAtMs`，界面延迟 2.6 秒刷新。

### 7.4 新增一种手动操作的步骤

1. `RuntimeAction` 加 `TYPE_xxx` 常量；
2. `RuntimeStateService` 的分发处加分支（执行前做 pid/startTime 校验、前台校验）；
3. 结果写进 `lastActionMessage`；
4. App 侧在 `AppSettingsSheet` 里构造 `RuntimeAction` + `sendActions`；
5. 单测覆盖不到，真机看日志 + 界面提示。

---

## 8. 内存回收子系统

`memory/MemoryService` 是入口，`MemoryService.start()` 起一个后台线程循环：

```
loop()  // 周期 = settings.sampleIntervalMs（1–120 秒，sanitize 保证）
 └─ tick(settings)
      ├─ handleForcedRequest(settings)      // requestSeq 变化 → 强制跑一轮
      ├─ PSI 读取（PsiMonitor.read）        // some/full avg10
      ├─ watermarkLevel(settings)           // MemAvailable/MemTotal 水位 + 迟滞
      ├─ 压力等级 = max(PSI 等级, 水位等级)
      ├─ 冷却检查（cooldownMs）
      ├─ reclaimCycle(settings, level, forced)
      │    ├─ collectCandidates()           // 只挑「已冻结 + 允许回收 + 足够大」的应用
      │    ├─ CgroupMemory.reclaim(dir, bytes, swap)   // 写 memory.reclaim
      │    ├─ compactProcesses(appRecord)   // CompactHelper.compact → CachedAppOptimizer
      │    ├─ reclaimForegroundGroup()      // 可选：foreground 组
      │    └─ compactForegroundIfNeeded()   // 可选：可见应用冷页压缩
      └─ ProcessReaper.reap(settings)       // 可选：长时冻结的子进程清理
```

关键模块：

| 类 | 职责 | 注意 |
|---|---|---|
| `PsiMonitor` | 解析 `/proc/pressure/memory` | 不可用时返回 false，走水位兜底 |
| `WatermarkGate` | MemAvailable 水位 + 迟滞 | 阈值 `availableTriggerPct` / `availableHysteresisPct` |
| `CgroupMemory` | 找 uid 的 cgroup、读 `memory.current`、写 `memory.reclaim`、读 MemInfo | `memory.reclaim` 需 Linux 5.19+；不可用返回 -1 |
| `CompactHelper` | 反射调用 `CachedAppOptimizer.compactApp` | 反射失败要降级并只记一次日志 |
| `ForegroundGuard` | 写 top-app `memory.high`，原值存 `foreground_guard.orig` | 关开关 / 模块卸载要恢复；写入失败要重试 |
| `ProcessReaper` | 长时冻结后清理容器型子进程 | 只认 `:appbrand` `:xweb` `:sandbox` `:video` `:reader`；默认 dry-run |
| `ScreenState` | 是否亮屏 | `screenOffOnly` 用 |
| `MemorySettings` | 全部参数 + `sanitize()` | 手动改 JSON 的非法值在这里被夹回安全范围 |

约定：

- 强制轮（`requestSeq`）不受 PSI 阈值和冷却限制，用于「立即回收一次」；
- 回收前后都要复核 `isFrozen()`（解冻了就别动），避免把刚回来的应用打崩；
- 所有 `memory.reclaim` 写入都可能返回 `EAGAIN` / `EINVAL`，必须当正常失败处理并退避；
- 前台相关（`foregroundGuard` / `foregroundColdCompact` / `foregroundReclaim`）都是**实验性**，
  默认关闭；改这部分务必在真机上验证，不同 ROM cgroup 布局差异很大。

---

## 9. 反射与虚拟对象

- `reflect/CakeReflection`：按类名 + ClassLoader 找类 / 方法 / 字段，带缓存和错误日志；
- `virtuals/`：把反射拿到的系统对象包装成可读的 POJO（`ProcessRecord`、`ActivityRecord`、
  `BroadcastRecord`、`AudioPlaybackConfigurationReflect`、`ILocationListener`），
  让上层代码不用到处写字段名；
- 系统内部字段名 / 方法签名随版本变化，**新写反射时优先做「多候选 + 失败降级」**，
  不要把版本判断写死在业务代码里。

---

## 10. UI 层（Compose）

### 10.1 入口

```
MainActivity
 └─ CirnoTheme { AppBackground { AnnouncementHost { MainScreen() } } }
```

- `MainScreen()`：三 Tab（首页 / 软件列表 / 设置）+ 应用详情页（`AnimatedContent` 切换）；
- `HomeScreen()`：状态卡 + LSPosed 框架检测卡（shell 检查 `/data/adb/lspd` 等）+ 统计 + 快捷按钮；
- `MemoryScreen.kt` 里的 `SettingsScreen()`：设置页（外观 / 背景 / 内存回收 / 通用 / 配置备份 /
  小米兼容 / 关于），顶部搜索按卡片关键词过滤；「关于」以 `embedded = true` 并入，避免嵌套滚动；
- `AppSettingsSheet()`：应用面板（自动冻结、冻结选项折叠、白名单、进程规则、进程列表），
  长按应用弹 ModalBottomSheet，点击进入详情页都复用它；
- `AnnouncementHost`：公告状态机（见下）；
- `Theme.kt` / `Background.kt`：配色、形状、`CirnoMotion` 动效、背景图/渐变绘制。

### 10.2 状态与偏好

- `client/AppPrefs`：**界面偏好**（主题、背景、排序、显示系统软件、公告已读/检查时间），
  SharedPreferences + `mutableStateOf`（读界面即触发重组）；
- `client/AppOptionsStore`：**逐应用选项**（读写配置 JSON，`AppOptionsValue` 是不可变快照）；
- `client/ConfigBackup`：导出 / 导入（配置 + 界面偏好，SHA-256 校验，导入前自动备份）。

> 加逐应用选项时，务必同时更新 `AppOptions`、`AppOptionsValue`、`applyTo()`，三处缺一不可。

### 10.3 公告状态机（`screen/AnnouncementHost.kt`）

```
回到前台（距上次拉取 > 5 分钟）
  └─ AnnouncementChecker.fetch()   // raw.githubusercontent → jsDelivr，总超时 5 秒
       ├─ Available → seenKey = id + level + 内容指纹
       │    ├─ 和上次相同 → 什么都不做
       │    ├─ 紧急 level（critical/urgent/emergency/alert/high）→ 全屏通知，确认后才写已读
       │    └─ 其它 → 顶部小横条，点击展开二级面板
       ├─ Empty（404 / enabled=false）→ 什么都不做
       └─ Failed → 红色提醒条，3 秒自动消失
```

- `id` 相同但内容变了也算新公告（自测公告不用改 id）；
- 写入已读用**去重键**（`AnnouncementChecker.seenKey()`），不是裸 id；
- 紧急公告点空白不关、返回键可关，避免把用户困住。

### 10.4 图标 / 背景 / 图库

- `AppIconCache`：磁盘缓存应用图标（避免每次滚动都走 PackageManager）；
- `BackgroundStore` + `Sha256`：背景图导入时记录 SHA-256，加载前校验并作为「版本号」触发重载；
- `OnlineGalleryRepository`：Wallhaven 搜索 / Picsum 备用源，下载后落本地。

---

## 11. 小米 millet（Greeze）兼容

`module/millet_ctl.sh` 是唯一实现，App 的「小米兼容」卡片只是调用它并展示状态。

状态机（`status` / `present` / `active`）：

| 概念 | 判定 |
|---|---|
| `PRESENT` | 设备上存在 millet 相关文件 / 属性 / 服务 |
| `ACTIVE` | 用户态 Greeze 服务在跑，或相关 `persist.sys.*` 属性为 true |
| `CONFLICT` | `ACTIVE` 且本模块没有标记禁用（`millet_disabled`） |

**内核模块加载（`/proc/modules`）不算 ACTIVE** —— 很多第三方 ROM 复用了原厂内核但没有 MIUI 包，
按「加载了 .ko」判断会误报冲突。`[permanent]` 标记的模块 `rmmod` 必然失败，代码会直接跳过。

可逆手段：

1. 把 `persist.sys.gz.enable` / `persist.sys.millet.handshake` / `persist.sys.powmillet.enable`
   （存在时才）置 false，原值备份到 `millet_props.backup`；
2. 尽量 `rmmod millet_core`（permanent 模块跳过）；
3. 系统分区里找不到 `.ko` 时，可选地在模块目录做 overlay（`create_overlay` 返回 2 = 不适用）；
4. 「恢复」= 还原备份属性 + 删 overlay + 删标记。

调用点：`customize.sh`（刷入时）、`post-fs-data.sh`、`service.sh`（boot 再试一次）、
`uninstall.sh` / 模块 `disable`（恢复）、App 设置页（手动 apply/restore）。

**注意**：脚本里的「成功」文案必须如实反映 `EFFECTIVE` / `PROPS_CHANGED` / `OVERLAY` /
`KERNEL_PERMANENT` 这几个输出，不要写「已完全生效」。

---

## 12. Magisk / KernelSU 模块脚本

### `customize.sh`（刷入时）

1. 打印版本、检查 Android 版本 / 架构 / 必要工具；
2. 建 `/data/misc/CirnoRecycle/log` 并修 owner/mode/SELinux 上下文；
3. 从 zip 里装配套 APK（`pm install -r -d -g`），失败则落 `.apk_pending` 标记，
   由 `service.sh` 开机后补装（recovery 刷入时 PackageManager 还没起来）；
4. 检测小米 / HyperOS 并调用 `millet_ctl.sh`；
5. 生成 `/data/adb/service.d/cirno_recycle_plus_cleanup.sh`：
   模块被删除后，下次开机检测到模块目录不存在就卸载 App 并自删。

### `service.sh`（开机后）

等 `sys.boot_completed` → 修配置目录权限 → 补装 APK → 记录 LSPosed 状态 →
`millet_ctl.sh boot`（再试一次，因为 post-fs-data 时可能还有模块在用）。

### `post-fs-data.sh`（开机早期）

建目录 + `chcon`，在 system_server 启动前就绪；模块 disabled 时顺便恢复 millet。

### `uninstall.sh`

恢复 millet → 删 install.log → `pm uninstall`（失败没关系，cleanup 脚本兜底）。
**配置目录默认保留**（重装续用），彻底清理要手动 `rm -rf`。

---

## 13. 构建

### 环境

| 项 | 版本 / 说明 |
|---|---|
| JDK | **25**（`sourceCompatibility/targetCompatibility = VERSION_25`） |
| Gradle | 仓库自带 wrapper（9.3.x 验证过）；AGP 9.1.0、Kotlin 2.3.20 |
| Android SDK | compileSdk / targetSdk **36**，minSdk **31** |
| 依赖 | libxposed api/service 101、Gson、libsu 6、Lombok、Compose BOM 2026.03.01、haze |

### 常用命令

```powershell
# Release APK（签名用仓库里的公开测试密钥 signing/cirno-release.jks）
.\gradlew.bat :app:assembleRelease
# 输出 app/build/outputs/apk/release/app-release.apk

# 一键：单测 → APK → 主模块 zip（不含独立 ColorOS OTA 模块）
powershell -ExecutionPolicy Bypass -File scripts\build-release.ps1

# 只打包模块 zip（APK 已存在）
powershell -ExecutionPolicy Bypass -File scripts\package-module.ps1
```

### 本机（Windows）踩过的坑

- Gradle 访问用户目录被拒 → `GRADLE_USER_HOME` / `ANDROID_USER_HOME` / `TEMP` / `TMP`
  指到可写目录；
- Kotlin daemon 临时文件权限问题 → 加 `-Pkotlin.compiler.execution.strategy=in-process`；
  注意 PowerShell 传参要写成 `'-Pkotlin.compiler.execution.strategy=in-process'`（加引号），
  否则会被拆成 `-Pkotlin` + 剩余部分；
- 离线构建加 `--offline`（依赖已缓存在 `GRADLE_USER_HOME`）；
- `material3 1.4.0` 里 `MaterialExpressiveTheme` / `MotionScheme.expressive()` 是 **internal**，
  不要用；动效统一走 `ui/Theme.kt` 的 `CirnoMotion`；
- `.ps1` 文件必须存成 **UTF-8 with BOM**，否则 Windows PowerShell 5.1 按 ANSI 解析中文会报
  「字符串缺少终止符」；
- 用 `Invoke-RestMethod` 调 GitHub API 传中文时，body 要用 `[Text.Encoding]::UTF8.GetBytes(json)`，
  否则中文会变乱码 / 报 JSON 解析失败。

---

## 14. 测试

现有单测（`app/src/test/java/…`，纯 JVM，不依赖 Android 运行时）：

| 测试 | 覆盖 |
|---|---|
| `configs/AppOptionsLogicTest` | 选项默认值、进程规则、Gson 缺字段兼容 |
| `memory/MemoryLogicTest` | 压力分级 / 水位迟滞 / 回收参数校正 |
| `client/AnnouncementLogicTest` | 紧急等级判定、公告去重键 |
| `client/UpdateLogicTest` | 版本比较 |
| `client/Sha256Test` | 哈希 |
| `utils/*Test` | `FilePickerGuard` / `NetworkProxyGuard` / `PushChannelGuard` / `PushUtils` / `PKGUtils` |
| `CommonConstantsTest` | 白名单构造（防止 `Set.of` 重复元素崩类初始化） |

```powershell
.\gradlew.bat :app:testDebugUnitTest
```

本机 test worker 有环境问题时（`Could not write standard input to Gradle Test Executor`），
先用 Gradle 编译测试类，再直接跑 JUnitCore：

```powershell
.\gradlew.bat :app:compileDebugKotlin :app:compileDebugUnitTestJavaWithJavac
java -cp "<依赖classpath>;<javac输出>\debugUnitTest\classes;<debug kotlin-classes>" `
  org.junit.runner.JUnitCore nep.timeline.cirno.configs.AppOptionsLogicTest
```

> 依赖 classpath 里通常已经包含一份**旧的** `classes.jar`：一定要把新编译的
> `kotlin-classes` 和自己编译的测试类放在 classpath **最前面**，否则会
> `NoSuchMethodError`（改了新方法却还是跑旧类）。

---

## 15. 发布流程

### 版本号同步位置（每次发版都要改）

| 位置 | 字段 |
|---|---|
| `app/build.gradle.kts` | `versionCode` / `versionName` |
| `app/src/main/AndroidManifest.xml` | `com.flyingr.version` |
| `app/src/main/res/values/strings.xml` | `app_version` |
| `module/module.prop` | `version` / `versionCode`（如 v2.0.2 → 20200） |
| `update.json` | `version` / `versionCode` / 三个 URL |
| `module/action.sh`、`module/customize.sh` | 打印的版本号 |
| `CHANGELOG.md` | 新版本小节 |

### 发布动作

1. 提交改动到 `main`；
2. 打 **annotated tag** `vX.Y.Z` 并 push —— `.github/workflows/release.yml` 会自动：
   JDK 25 + SDK 36 构建 APK → 打包主模块 zip → 生成源码 zip →
  生成 `CHECKSUMS.txt` → 创建 Release（含 `v*beta*` / `v*test*` 自动标 pre-release）；
  Release 只发布源码包、主模块 zip 和独立 APK（另附 `CHECKSUMS.txt`），不再发布独立 ColorOS OTA 模块；
3. 等 CI 绿，核对 Release 资产与 `CHECKSUMS.txt`；
4. Release 说明可以按 `CHANGELOG.md` 的对应小节补全。

> 本机没有 `.git`，发版统一用 GitHub **Git Data API**：blobs → tree → commit →
> `PATCH refs/heads/main` → 建 tag。脚本参考 `D:\deepseek\.tmp\publish-*.ps1`
> （按「git blob sha = sha1("blob <len>\0" + content)」对比远端树，自动找出增删改）。

### `update.json`

仓库根目录，供 **模块更新**（`module.prop` 的 `updateJson`）和 **App 内更新检查**共用。
App 比较的是版本名，模块比较的是 `versionCode`；发版后要指向新 tag 的三个下载地址。
**beta / test 版本不推送**（保持指向最近的稳定版）。

### `announcement.json`（远程公告）

- 同样在仓库根目录，App 按 `raw.githubusercontent.com` → jsDelivr 顺序拉取，5 秒超时；
- 404 = 「暂时没有公告」，只有真正连不上才显示红色提醒条；
- `level` 决定呈现：`critical` / `urgent` / `emergency` / `alert` / `high` = **全屏通知**
  （确认后才写已读）；其它（`info` / `warn`…）= 顶部小横条 + 点击展开详情；
- 去重键 = `id + level + 内容指纹`，**改内容即使不改 id 也会重新提示**；
- 改完记得 purge jsDelivr 缓存：
  `https://purge.jsdelivr.net/gh/<owner>/<repo>@main/announcement.json`；
- 每次发版默认把当期的 `announcement.json` 一起提交（内容写「这版修了什么 / 注意什么」即可）。

---

## 16. 代码约定与踩坑清单

1. **默认值就是升级行为**：给新字段加默认值时，先想「老用户升级后应该是什么行为」。
2. **集合必须可变**：`ApplicationSettings.whiteApps` / `appOptions` 不能用 `Set.of` / 不可变集合
   （v1.2.1 曾因 `Set.of` 重复元素在类初始化时崩掉整个进程）。
3. **AppOptions 三处同步**：`AppOptions`（存储）、`AppOptionsValue`（UI 快照）、`applyTo()`（回写）。
4. **配置文件读写都要加锁**：App 侧 `synchronized(ConfigWriter.LOCK)`；写用临时文件 + 原子替换。
5. **hook 里不做重活**：读文件、起进程、长循环一律挪到 Handler / 后台线程。
6. **不要持有 `FreezerService.LOCK` 调系统接口**：历史上踩过「持锁回调 → 死锁」。
7. **冻结前后状态要复核**：异步动作（延迟冻结 / 回收）执行前重查 `isFrozen()` / `isProtected()`。
8. **UI 不可变快照**：Compose 里只比较不可变对象，`AppOptionsValue` 用 `copy()` 更新。
9. **接口文案要如实**：millet / 内存回收的「成功」要按实际结果输出，别写「已完全生效」。
10. **不要改 system 分区**：所有改动可逆（属性备份、overlay 可删、`memory.high` 原值有备份）。
11. **日志**：system_server 侧用 `Log`（写 `current.log`，启动时轮转成 `last.log`）；
    App 侧用 `Toast` 提示 + `Log`。
12. **协议字段加注释**：`RuntimeState` 有 `version` 字段，改结构时递增，App 侧可做兼容。
13. **GPL-3.0**：二次分发必须开源同协议，保留上游版权声明与 `cirno.png` / `cirno.svg` 的来源说明。

---

## 17. 已知缺口 / 可以接着做的事

- 真机验证有限：不同 ROM（HyperOS / ColorOS / 类 AOSP）在 cgroup 布局、PSI、`memory.reclaim`
  支持度上差异大，前台三项实验功能需要更多实测；
- 老内核（< 5.19）没有 `memory.reclaim`，目前只退化为 `compactApp`，可以补「按 cgroup 写
  `memory.reclaim` 不可用时改用 `process_madvise`」的评估（需要 JNI，慎重）；
- FGS（前台服务）检测在 v1.7.1 被删除，如果要做「有 FGS 不冻结」需要重新实现；
- 公告只支持单条（取数组第一条），要多条轮播需要改协议与已读记录结构；
- 图标 / 背景的图片缓存没有清理入口，长期使用会占几十 MB；
- `notes/` 下的本地笔记（问题清单、backlog）按约定**不入库**，接手时按需重建。

---

## 附录 A：常用调试命令

```bash
# 模块日志（system_server 注入后写的）
adb shell su -c 'tail -n 200 /data/misc/CirnoRecycle/log/current.log'

# 配置
adb shell su -c 'cat /data/misc/CirnoRecycle/GlobalSettings.json'
adb shell su -c 'cat /data/misc/CirnoRecycle/ApplicationSettings.json'

# 运行时状态
adb shell su -c 'cat /data/misc/CirnoRecycle/RuntimeState.json' | head -c 2000

# 某个 uid 的 cgroup 与内存
adb shell su -c 'cat /sys/fs/cgroup/uid_10123/memory.current'
adb shell su -c 'ls /sys/fs/cgroup/uid_10123/ | grep -E "memory|freeze"'

# 内核是否支持 memory.reclaim / PSI
adb shell 'ls /sys/fs/cgroup/memory.reclaim 2>/dev/null; cat /proc/pressure/memory'

# 冻结状态（直接看 cgroup）
adb shell su -c 'cat /sys/fs/cgroup/uid_10123/cgroup.freeze'

# millet 状态
adb shell su -c 'sh /data/adb/modules/cirno_recycle_plus/millet_ctl.sh status'
```

## 附录 B：Hook 清单（`master/AndroidHooks.java`）

| 主题 | Hook |
|---|---|
| 缓存 / 优化 | `CacheEnableFreezerHook`、`CacheUseFreezerHook` |
| ANR | `ANRHook`、`ANRErrorStateHook`、`ANRHelperHooks` |
| 信号 | `SendSignalHook`、`SendSignalQuietHook` |
| 音频 | `AudioStateHook`、`PlayerBanHook`、`SendMediaButtonHook` |
| 定位 | `ListenerRegisterHook`、`ListenerUnregisterHook` |
| 输入法 | `InputMethodManagerService` |
| 自动填充 / 凭证 | `AutofillManagerServiceImplHook`、`AutofillSessionRemoveHook`、`CredentialManagerServiceImplHook`、`CredentialRequestSessionFinishHook` |
| 网络 / 闹钟 | `NetworkManagerHook`、`AlarmManagerService` |
| 广播 | `BroadcastIntentHook`、`BroadcastDeliveryHook`（< Android 15）/ `BroadcastSkipHook`（≥ 15） |
| WakeLock | `WakeLockHook` |
| Activity / Provider / Service | `ActivityManagerServiceHook`、`ActivityStatsHook`、`ActivityLaunchThawHook`、`ActivityResumeThawHook`、`ContentProviderThawHook`、`ServiceStartHook` |
| 进程 | `ProcessAddHook`、`ProcessRemoveHook` |
| Binder | `HansKernelUnfreezeHook`、`MilletBinderTransHook` |
| 录音 | `RecorderEventHook`、`ReleaseRecorderHook` |
| VPN | `VpnStateHook` |
| 悬浮窗 | `WindowAddHook`、`WindowViewVisibilityHook`、`WindowAppOpStateInitHook`、`WindowAppOpVisibilityHook`、`WindowRemoveHook` |
| PendingIntent | `PendingIntentHook` |

## 附录 C：关键文件速查

| 想改什么 | 去哪看 |
|---|---|
| 冻结判定 / 解冻路径 | `services/FreezerService.java`、`entity/AppRecord.java`、`entity/AppState.java` |
| 哪些应用永远不能冻 | `utils/SystemAppGuard.java`、`CommonConstants.java`、`configs/checkers/AppConfigs.java` |
| 内存回收参数 / 逻辑 | `memory/MemorySettings.java`、`memory/MemoryService.java` |
| cgroup / PSI / compact 细节 | `memory/CgroupMemory.java`、`memory/PsiMonitor.java`、`memory/CompactHelper.java` |
| 配置字段与读写 | `configs/settings/*`、`configs/ConfigManagerJson.java`、`configs/ConfigWriter.kt` |
| 状态 / 手动冻结通道 | `runtime/*`、`client/RuntimeClient.kt` |
| UI 主结构 | `screen/MainScreen.kt`、`screen/MemoryScreen.kt`、`screen/AppSettingsSheet.kt` |
| 主题 / 动效 / 背景 | `ui/Theme.kt`、`ui/Background.kt` |
| 公告 / 更新 | `client/AnnouncementChecker.kt`、`screen/AnnouncementHost.kt`、`client/UpdateChecker.kt` |
| 内置保护规则 / 「装完也能改」 | `configs/settings/ApplicationSettings.java`、`configs/checkers/AppConfigs.java`、`screen/AppSettingsSheet.kt`、`screen/SettingsCards.kt` |
| 锁顺序 / hook 安全（死锁） | 本文 5.4 节；`utils/FilePickerGuard.java`、`services/FreezerService.java`（`temporaryUnfreezeFast`）、`services/ProcessService.java` |
| 模块脚本 / 小米兼容 | `module/*.sh`、`module/module.prop` |
| 发布 / CI | `.github/workflows/release.yml`、`update.json`、`announcement.json`、`scripts/*.ps1` |
