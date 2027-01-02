package nep.timeline.cirno.runtime;

import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import nep.timeline.cirno.CommonConstants;
import nep.timeline.cirno.GlobalVars;
import nep.timeline.cirno.configs.ConfigManager;
import nep.timeline.cirno.configs.checkers.AppConfigs;
import nep.timeline.cirno.configs.settings.AppOptions;
import nep.timeline.cirno.entity.AppRecord;
import nep.timeline.cirno.entity.AppState;
import nep.timeline.cirno.log.Log;
import nep.timeline.cirno.memory.CgroupMemory;
import nep.timeline.cirno.services.AppService;
import nep.timeline.cirno.services.FreezerService;
import nep.timeline.cirno.services.RekernelXService;
import nep.timeline.cirno.services.NetworkSpeedMonitor;
import nep.timeline.cirno.threads.Handlers;
import nep.timeline.cirno.utils.ProcessStat;
import nep.timeline.cirno.utils.RWUtils;
import nep.timeline.cirno.virtuals.ProcessRecord;

/**
 * 运行时状态服务 (运行在 system_server 里).
 *
 * <p>做两件事:
 * <ol>
 *     <li>每 2 秒把所有「有存活进程」的应用的冻结状态 / 进程列表写成
 *         {@link RuntimeFiles#STATE_FILE}, App 读它来显示「已冻结」和进程列表;</li>
 *     <li>轮询 {@link RuntimeFiles#ACTIONS_FILE}, 执行 App 下发的「手动冻结/解冻进程」
 *         请求, 并把执行结果写回状态文件.</li>
 * </ol>
 *
 * <p>为什么用文件而不是 binder / ContentProvider: 模块跑在 system_server 里, 而 App 是普通
 * 应用进程, 两者之间没有现成的通道; 文件 + root 读写最省事, 也不需要额外权限.
 * 写状态文件用「临时文件 + rename」保证 App 永远读不到半个 JSON.
 *
 * <p>性能: 状态内容没变化时只在超过 {@link #HEARTBEAT_MS} 时补写一次心跳时间戳,
 * 正常待机时几乎不产生磁盘写入.
 */
public final class RuntimeStateService {
    private static final int LOOP_INTERVAL_MS = 2000;
    private static final long HEARTBEAT_MS = 10_000L;
    /** 操作序号允许比当前时间戳大多少: 超过说明文件被手改成非法值 / long 溢出. */
    private static final long MAX_ACTION_SEQ_FUTURE_MS = 10L * 366L * 24L * 3600L * 1000L;

    /**
     * cgroup 内存采样间隔 (毫秒).
     *
     * <p>状态文件靠「内容签名」判断要不要重写: 精确到 KB 的 {@code memory.current} 每 2 秒都在
     * 抖动, 会让签名每 2 秒都变, 磁盘写入量翻好几倍. 15 秒一次的粗粒度数据对界面展示足够了.
     */
    private static final long MEMORY_SAMPLE_INTERVAL_MS = 15_000L;

    /** 内存采样量化单位: 1 MB. 几十 KB 的抖动不值得单独写一次状态文件. */
    private static final long MEMORY_SAMPLE_QUANTUM_BYTES = 1024L * 1024L;

    /** 状态文件里网速的量化单位: 1 KB/s (理由同内存, 见 buildAppState 里的注释). */
    private static final long NETWORK_SPEED_QUANTUM_BPS = 1024L;

    /** 计算签名时用的空网速数组, 避免每次 tick 都 new 一个 0 长度数组. */
    private static final long[] EMPTY_SPEEDS = new long[0];

    /** 内存采样缓存: 「包名#用户」 -> 上次采样结果. 只缓存有存活进程的应用, 数量很小. */
    private static final Map<String, MemorySample> MEMORY_SAMPLES = new ConcurrentHashMap<>();
    /** 内存采样缓存超过这个数量时清理一次过期项 (防止卸载应用的记录无限堆积). */
    private static final int MEMORY_SAMPLE_CACHE_MAX = 256;
    /** 内存采样缓存项的最长保留时间: 超过就认为对应应用已经不在运行. */
    private static final long MEMORY_SAMPLE_CACHE_TTL_MS = 60_000L;
    /** 读不到 cgroup 内存时只提示一次 (部分内核没开 memory 控制器, 属于正常情况). */
    private static boolean memorySampleFailedLogged;

    private static final AtomicBoolean STARTED = new AtomicBoolean(false);

    /** 上一次写入的状态内容 (不含 updatedAtMs, 用于判断是否有变化). */
    private static String lastSignature;
    private static long lastWriteElapsedMs;
    private static long lastExecutedSeq;
    private static long lastActionAtMs;
    private static String lastActionMessage = "";
    private static boolean writeFailedLogged;
    /** 读取 RuntimeActions.json 失败时只提示一次, 下次读取成功后恢复告警 (调用方每 2 秒轮询). */
    private static boolean actionsReadFailedLogged;
    /** 网速采样抛异常时只提示一次 (正常情况下 NetworkSpeedMonitor 自己会降级, 不应该走到这里). */
    private static boolean networkSampleFailedLogged;
    private static final java.util.Set<String> APP_STATE_FAILED_KEYS = ConcurrentHashMap.newKeySet();
    private static long lastActionsModified = Long.MIN_VALUE;
    private static long lastActionsLength = Long.MIN_VALUE;
    private static long lastBadActionsModified = Long.MIN_VALUE;
    private static long lastBadActionsLength = Long.MIN_VALUE;

    private RuntimeStateService() {
    }

    public static void start() {
        if (!STARTED.compareAndSet(false, true))
            return;

        // 先处理「本次开机之前就存在的操作文件」: 只登记序号基线, 不重放.
        // 必须在第一次 tick 之前做, 否则模块启动后 App 立刻下发的第一个真实操作会被当成基线丢掉.
        initializeActionBaseline();
        Log.i("运行时状态服务已启动 (冻结状态显示 / 手动进程冻结通道)");
        Handlers.runtime.post(RuntimeStateService::loop);
    }

    /**
     * 模块启动时读一次已有的 {@code RuntimeActions.json}.
     *
     * <p>两种情况会把它丢掉: 上一次开机残留 (bootTime 对不上), 或者序号不大于基线
     * (说明这次 system_server 软重启前已经执行过). 之后 App 再写入的新序号才会被执行.
     */
    private static void initializeActionBaseline() {
        File file = new File(RuntimeFiles.ACTIONS_FILE);
        if (!file.exists())
            return;

        String json = readActionsFile(file);
        if (json == null) {
            lastActionsModified = Long.MIN_VALUE;
            lastActionsLength = Long.MIN_VALUE;
            return;
        }
        if (json.trim().isEmpty()) {
            file.delete();
            return;
        }

        try {
            RuntimeActions actions = RuntimeFiles.gson().fromJson(json, RuntimeActions.class);
            if (actions == null) {
                Log.w("启动时发现损坏的 RuntimeActions.json, 已删除");
                file.delete();
                lastActionsModified = Long.MIN_VALUE;
                lastActionsLength = Long.MIN_VALUE;
                return;
            }

            if (Math.abs(actions.bootTimeMs - RuntimeFiles.bootTimeMs()) > RuntimeFiles.BOOT_TIME_TOLERANCE_MS) {
                // 上一次开机留下的操作: 直接删掉, 绝不能执行.
                file.delete();
                lastActionsModified = Long.MIN_VALUE;
                lastActionsLength = Long.MIN_VALUE;
                return;
            }

            // 序号被手改成 0 / 负数 / 天文数字时, 直接丢弃文件并重建基线, 避免手动操作通道永久失效.
            if (!isSeqValid(actions.seq)) {
                file.delete();
                lastActionsModified = Long.MIN_VALUE;
                lastActionsLength = Long.MIN_VALUE;
                return;
            }

            if (actions.seq > lastExecutedSeq)
                lastExecutedSeq = actions.seq;
        } catch (RuntimeException e) {
            Log.w("启动时发现损坏的 RuntimeActions.json, 已删除: " + e);
            file.delete();
            lastActionsModified = Long.MIN_VALUE;
            lastActionsLength = Long.MIN_VALUE;
        }
    }

    /** 操作序号是否合法 (正数且不在太远的未来; 用于识别手改文件和 long 溢出). */
    private static boolean isSeqValid(long seq) {
        return seq > 0L && seq <= System.currentTimeMillis() + MAX_ACTION_SEQ_FUTURE_MS;
    }

    private static void loop() {
        try {
            tick();
        } catch (Throwable throwable) {
            Log.e("运行时状态服务异常", throwable);
        }
        Handlers.runtime.postDelayed(RuntimeStateService::loop, LOOP_INTERVAL_MS);
    }

    private static void tick() {
        // FileObserver 可能漏掉 root shell 写 /data/misc 的事件; 每 2 秒按 mtime 兜底重载.
        ConfigManager.manager.reloadIfChanged();

        boolean actionExecuted = processPendingActions();

        // 先把「应用选项 / 进程规则改动」对齐到实际 cgroup 状态 (每 2 秒一次):
        // 关掉自动冻结后必须解冻、规则排除的进程必须解冻、全部冻结但还没上报的要补上报.
        reconcileFreezeStates();

        RuntimeState state = buildState();
        long now = SystemClock.elapsedRealtime();

        // 先算「去掉时间戳后的内容」作为签名: 只要状态没变, 就不必每 2 秒写一次文件.
        // 网速也必须排除在签名之外: 只要有后台流量, 量化后的值几乎每 2 秒都在变, 放进签名
        // 会让整份 JSON 每 2 秒重写一次 (原本 10 秒心跳退化成 2 秒), 而界面并不展示这个值.
        // 做法是「临时清零 -> 算签名 -> 还原」, 写文件时仍然带真实值 (最多滞后一个心跳).
        long[] speeds = detachNetworkSpeeds(state);
        state.updatedAtMs = 0L;
        String signature = RuntimeFiles.gson().toJson(state);
        attachNetworkSpeeds(state, speeds);

        boolean changed = !signature.equals(lastSignature);
        boolean heartbeat = now - lastWriteElapsedMs >= HEARTBEAT_MS;
        if (!changed && !heartbeat && !actionExecuted)
            return;

        state.updatedAtMs = System.currentTimeMillis();
        if (writeState(state)) {
            lastSignature = signature;
            lastWriteElapsedMs = now;
            writeFailedLogged = false;
        } else if (!writeFailedLogged) {
            writeFailedLogged = true;
            Log.w("写入运行时状态失败, 界面可能无法显示冻结状态: " + RuntimeFiles.STATE_FILE);
        }
    }

    /**
     * 计算状态签名前把每个应用的网速临时清零, 返回原值, 供 {@link #attachNetworkSpeeds} 还原.
     *
     * <p>网速是唯一一个「只要有流量就每 2 秒都变」的字段, 放进签名会让状态文件每 2 秒重写一次;
     * 界面目前不展示它, 所以只让它随心跳 (10 秒) 更新就够了.
     */
    private static long[] detachNetworkSpeeds(RuntimeState state) {
        if (state.apps == null || state.apps.isEmpty())
            return EMPTY_SPEEDS;

        long[] speeds = new long[state.apps.size()];
        for (int index = 0; index < speeds.length; index++) {
            AppRuntimeState app = state.apps.get(index);
            if (app == null)
                continue;
            speeds[index] = app.networkSpeedBps;
            app.networkSpeedBps = 0L;
        }
        return speeds;
    }

    /** 把 {@link #detachNetworkSpeeds} 清零过的网速还原回状态对象. */
    private static void attachNetworkSpeeds(RuntimeState state, long[] speeds) {
        if (speeds.length == 0 || state.apps == null)
            return;
        int count = Math.min(speeds.length, state.apps.size());
        for (int index = 0; index < count; index++) {
            AppRuntimeState app = state.apps.get(index);
            if (app != null)
                app.networkSpeedBps = speeds[index];
        }
    }

    /** 按当前配置对齐每个应用的冻结状态 (见 FreezerService.reconcile). */
    private static void reconcileFreezeStates() {
        List<AppRecord> records = AppService.getAll();
        if (records == null)
            return;

        for (AppRecord appRecord : records) {
            if (appRecord == null)
                continue;
            try {
                FreezerService.reconcile(appRecord);
            } catch (Throwable throwable) {
                String failureKey = appRecord.getPackageName() + "#" + appRecord.getUserId();
                if (APP_STATE_FAILED_KEYS.add("reconcile:" + failureKey)) {
                    Log.w("对齐冻结状态失败: " + throwable);
                }
            }
        }
    }

    private static RuntimeState buildState() {
        RuntimeState state = new RuntimeState();
        state.version = 1;
        state.bootTimeMs = RuntimeFiles.bootTimeMs();
        state.lastActionSeq = lastExecutedSeq;
        state.lastActionMessage = lastActionMessage;
        state.lastActionAtMs = lastActionAtMs;
        state.rekernelXConnected = RekernelXService.isConnected();
        state.rekernelXMonitoredUids = RekernelXService.monitoredUidCount();

        List<AppRecord> records = AppService.getAll();
        if (records == null)
            return state;

        for (AppRecord appRecord : records) {
            if (appRecord == null || appRecord.getPackageName() == null)
                continue;

            try {
                AppRuntimeState app = buildAppState(appRecord);
                if (app != null)
                    state.apps.add(app);
            } catch (Throwable throwable) {
                // 单个应用状态生成失败 (反射字段被回收等) 不能影响整个列表.
                String failureKey = appRecord.getPackageName() + "#" + appRecord.getUserId();
                if (APP_STATE_FAILED_KEYS.add(failureKey)) {
                    Log.w("生成应用运行状态失败 " + failureKey + ": " + throwable);
                }
            }
        }

        state.apps.sort((left, right) -> {
            int result = left.packageName.compareTo(right.packageName);
            return result != 0 ? result : Integer.compare(left.userId, right.userId);
        });
        return state;
    }

    private static AppRuntimeState buildAppState(AppRecord appRecord) {
        List<ProcessRuntimeState> processes = new ArrayList<>();
        int live = 0;
        int frozenCount = 0;
        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord == null || processRecord.isDeathProcess())
                continue;

            ProcessRuntimeState process = new ProcessRuntimeState();
            process.pid = processRecord.getPid();
            process.name = processRecord.getProcessName();
            process.frozen = processRecord.isFrozen();
            process.manuallyFrozen = processRecord.isManuallyFrozen();
            // 用 ProcessRecord 缓存的启动时间, 避免每 2 秒对每个进程都读一次 /proc.
            process.startTime = processRecord.getStartTime();
            processes.add(process);
            live++;
            if (process.frozen)
                frozenCount++;
        }

        // 没有存活进程的应用不写进状态文件: 界面显示「未运行」即可, 也能让文件保持很小.
        if (live == 0)
            return null;

        AppRuntimeState app = new AppRuntimeState();
        app.packageName = appRecord.getPackageName();
        app.userId = appRecord.getUserId();
        app.uid = appRecord.getUid();
        app.frozen = appRecord.isFrozen();
        app.liveProcesses = live;
        app.frozenProcesses = frozenCount;
        app.processes = processes;

        AppState appState = appRecord.getAppState();
        if (appState != null) {
            app.visible = appState.isVisible();
            app.audio = appState.isAudio();
            app.location = appState.isLocation();
            app.recording = appState.isRecording();
            app.vpn = appState.isVpn();
            app.overlay = appState.isOverlay();
            app.bubble = FreezerService.isBubbleProtected(appState);
            // 网速: 跟着 2 秒 tick 采样 (NetworkSpeedMonitor 内部限频到每秒一次), 结果写回
            // AppState, 这样状态文件显示的值和冻结判断用的值是同一份, 不会对不上.
            // 写进状态文件前量化到 1 KB/s: 精确字节/秒会让「去掉时间戳的内容签名」只要有
            // 后台流量就每 2 秒变一次, 磁盘写入量翻几倍; 界面也只展示到 KB 级.
            AppOptions options = AppConfigs.getOptions(appRecord.getPackageName(), appRecord.getUserId());
            int threshold = GlobalVars.globalSettings == null
                    ? 0 : GlobalVars.globalSettings.effectiveNetworkSpeedThresholdKbps();
            if (threshold > 0 && options.allowNetworkSpeedExemption)
                app.networkSpeedBps = quantizeNetworkSpeed(sampleNetworkSpeed(appState, appRecord.getUid()));
            else {
                appState.setNetworkSpeedBps(0L);
                app.networkSpeedBps = 0L;
            }
        }
        // 内存: 15 秒限频 + 量化到 1 MB, 避免状态文件签名每 2 秒都变 (见 MEMORY_SAMPLE_INTERVAL_MS).
        // 注意这里在 live == 0 提前返回之后, 不会为「没在运行的应用」多做一次 IO.
        MemorySample memory = sampleMemory(appRecord);
        app.memoryBytes = memory.bytes;
        app.memoryApprox = memory.approx;
        return app;
    }

    /**
     * 状态文件里展示用的网速量化: 取整到 1 KB/s, 不足 1 KB/s 归 0.
     *
     * <p>只影响「写给别人看的那份 JSON」, {@link AppState} 里仍然是精确值, 冻结判断不受影响.
     */
    private static long quantizeNetworkSpeed(long bps) {
        if (bps < NETWORK_SPEED_QUANTUM_BPS)
            return 0L;
        return (bps / NETWORK_SPEED_QUANTUM_BPS) * NETWORK_SPEED_QUANTUM_BPS;
    }

    /**
     * 采样网络速率并写回 {@link AppState}.
     *
     * <p>包一层 try/catch: 采样实现 (TrafficStats) 在个别 ROM 上会抛异常, 而这段代码跑在
     * system_server 里 —— 任何新增采样都不允许把 system_server 带崩, 失败只记一次日志.
     *
     * @return 字节/秒; 失败时返回 AppState 里上一次的值 (可能是 0)
     */
    private static long sampleNetworkSpeed(AppState appState, int uid) {
        try {
            NetworkSpeedMonitor.sampleInto(appState, uid);
        } catch (Throwable throwable) {
            if (!networkSampleFailedLogged) {
                networkSampleFailedLogged = true;
                Log.w("采样网络速率失败, 已跳过: " + throwable);
            }
        }
        return appState.getNetworkSpeedBps();
    }

    /**
     * 读取应用 cgroup 内存 (字节), 带 15 秒限频与 1 MB 量化.
     *
     * <p>为什么限频: {@code CgroupMemory.getCurrentBytes} 要读一次
     * {@code /sys/fs/cgroup/.../memory.current}, 数值每 2 秒都在小幅抖动. 状态文件是靠
     * 「去掉时间戳后的内容签名」决定要不要重写的, 精确值会让签名每次都变, 磁盘写入量翻几倍;
     * 界面只需要「大概占了多少内存」, 15 秒 + 1 MB 的粒度完全够用.
     *
     * <p>为什么缓存放在静态 Map: 状态服务是进程级单例, tick 串行执行, 不需要也不应该用
     * Handler 或额外线程去刷这个值.
     *
     * @return 字节数; 0 表示未知 (读不到 / 内核没有开启 memory 控制器)
     */
    private static MemorySample sampleMemory(AppRecord appRecord) {
        String key = appRecord.getPackageName() + "#" + appRecord.getUserId();
        long now = SystemClock.elapsedRealtime();

        MemorySample cached = MEMORY_SAMPLES.get(key);
        if (cached != null) {
            long age = now - cached.sampledAtMs;
            if (age >= 0L && age < MEMORY_SAMPLE_INTERVAL_MS)
                return cached;
        }

        long bytes = -1L;
        try {
            bytes = CgroupMemory.getCurrentBytes(appRecord.getUid());
            if (bytes <= 0L) {
                // 兜底: 少数 ROM 的 uid_* 目录不在常见位置, 或 uid 层没有 memory.current.
                // 从该应用存活进程的 /proc/<pid>/cgroup 找到它真正所在的 uid_* 目录再读一次.
                for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
                    if (processRecord == null || processRecord.isDeathProcess())
                        continue;
                    String dir = CgroupMemory.resolveUidDirFromPid(processRecord.getPid());
                    if (dir == null)
                        continue;
                    long resolved = CgroupMemory.getCurrentBytes(dir);
                    if (resolved > 0L) {
                        bytes = resolved;
                        break;
                    }
                }
            }
        } catch (Throwable throwable) {
            bytes = -1L;
            logMemorySampleFailedOnce("读取应用 cgroup 内存失败, 已跳过: " + throwable);
        }

        // 二级兜底: cgroup 没有 memory.current / 路径探测失败时, 用各存活进程的 VmRSS 之和.
        // 这样至少能给出一个可用的近似占用, 而不是所有手机都只显示「内存未知」.
        boolean approx = false;
        if (bytes <= 0L) {
            long rss = sampleRssBytes(appRecord);
            if (rss > 0L) {
                bytes = rss;
                approx = true;
            }
        }

        if (bytes <= 0L) {
            logMemorySampleFailedOnce("读不到应用内存 (cgroup memory.current 与 /proc VmRSS 都失败), "
                    + "界面将显示「内存未知」");
            // 缓存一个「未知」值, 15 秒内不再重复读文件; 之后仍然会重试 (cgroup 目录可能晚出现).
            MemorySample unknown = new MemorySample(now, 0L, false);
            MEMORY_SAMPLES.put(key, unknown);
            return unknown;
        }

        // 向下取整到 1 MB, 但大于 0 的值至少保留 1 MB:
        // 0 专门表示「未知」, 否则一个只占几百 KB 的运行中应用会被界面误判成未知.
        long quantized = Math.max(
                MEMORY_SAMPLE_QUANTUM_BYTES,
                (bytes / MEMORY_SAMPLE_QUANTUM_BYTES) * MEMORY_SAMPLE_QUANTUM_BYTES
        );
        MemorySample sample = new MemorySample(now, quantized, approx);
        MEMORY_SAMPLES.put(key, sample);
        purgeStaleMemorySamples(now);
        return sample;
    }

    /**
     * 备用内存采样: 累加应用所有存活进程的 VmRSS.
     *
     * <p>只在 cgroup memory.current 不可用时调用; VmRSS 不含页缓存, 多个进程共享的页会被重复计算,
     * 所以界面会用「≈」标记这是近似值.
     */
    private static long sampleRssBytes(AppRecord appRecord) {
        long total = 0L;
        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord == null || processRecord.isDeathProcess())
                continue;
            long rss = ProcessStat.getRssBytes(processRecord.getPid());
            if (rss > 0L)
                total += rss;
        }
        return total;
    }

    /**
     * 清掉过期 / 超量的内存采样缓存.
     *
     * <p>应用被卸载或长期不运行时, 它的缓存项再也不会被访问; 只增不减的 Map 会随着安装列表
     * 变化慢慢变大. 每轮只做一次 O(n) 扫描, 且只在「缓存超过阈值」或「有过期项」时才动手.
     */
    private static void purgeStaleMemorySamples(long now) {
        if (MEMORY_SAMPLES.isEmpty())
            return;
        if (MEMORY_SAMPLES.size() <= MEMORY_SAMPLE_CACHE_MAX)
            return;
        MEMORY_SAMPLES.entrySet().removeIf(entry -> {
            MemorySample sample = entry.getValue();
            return sample == null || now - sample.sampledAtMs > MEMORY_SAMPLE_CACHE_TTL_MS;
        });
    }

    /** 内存采样失败只提示一次: 每 2 秒刷一行日志没有任何意义. */
    private static void logMemorySampleFailedOnce(String message) {
        if (memorySampleFailedLogged)
            return;
        memorySampleFailedLogged = true;
        Log.w(message);
    }

    private static boolean writeState(RuntimeState state) {
        File target = new File(RuntimeFiles.STATE_FILE);
        File dir = target.getParentFile();
        try {
            if (dir != null && !dir.exists() && !dir.mkdirs())
                return false;

            String json = RuntimeFiles.gson().toJson(state);
            File temp = new File(dir, RuntimeFiles.STATE_FILE_NAME + ".tmp");
            RWUtils.writeStringToFile(temp, json);

            // rename 在同一分区内是原子的: 读方要么看到旧文件, 要么看到完整的新文件.
            if (temp.renameTo(target))
                return true;

            if (target.exists() && !target.delete())
                return false;
            if (temp.renameTo(target))
                return true;

            temp.delete();
            return false;
        } catch (IOException | RuntimeException e) {
            Log.w("写入运行时状态异常: " + e);
            return false;
        }
    }

    /**
     * 读取 App 写的操作文件.
     *
     * <p>App 用 root 写这个文件, 属主是 root; system_server 以 system 用户读, 所以 App 侧写完
     * 会 chmod 0644. 万一还是读不到 (某些 root 方案权限严格), 只提示一次, 不每 2 秒刷日志.
     */
    private static String readActionsFile(File file) {
        try {
            String json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            actionsReadFailedLogged = false;
            return json;
        } catch (IOException | RuntimeException e) {
            if (!actionsReadFailedLogged) {
                actionsReadFailedLogged = true;
                Log.w("读取手动操作文件失败, 手动冻结可能不可用: " + e);
            }
            return null;
        }
    }

    /**
     * 轮询并执行 App 下发的操作.
     *
     * @return 本次是否执行了操作 (执行后需要立即写一版状态文件, 让界面尽快看到结果)
     */
    private static boolean processPendingActions() {
        File file = new File(RuntimeFiles.ACTIONS_FILE);
        if (!file.exists())
            return false;

        long modified = file.lastModified();
        long length = file.length();
        if (modified == lastActionsModified && length == lastActionsLength)
            return false;
        lastActionsModified = modified;
        lastActionsLength = length;

        String json = readActionsFile(file);
        if (json == null) {
            lastActionsModified = Long.MIN_VALUE;
            lastActionsLength = Long.MIN_VALUE;
            return false;
        }
        if (json.trim().isEmpty()) {
            file.delete();
            lastActionsModified = Long.MIN_VALUE;
            lastActionsLength = Long.MIN_VALUE;
            return false;
        }

        RuntimeActions actions;
        try {
            actions = RuntimeFiles.gson().fromJson(json, RuntimeActions.class);
        } catch (RuntimeException e) {
            logBadActionsOnce(modified, length, "手动操作文件 JSON 损坏, 已删除: " + e);
            file.delete();
            lastActionsModified = Long.MIN_VALUE;
            lastActionsLength = Long.MIN_VALUE;
            return false;
        }
        if (actions == null) {
            logBadActionsOnce(modified, length, "手动操作文件内容为空或格式错误, 已删除");
            file.delete();
            lastActionsModified = Long.MIN_VALUE;
            lastActionsLength = Long.MIN_VALUE;
            return false;
        }
        lastBadActionsModified = Long.MIN_VALUE;
        lastBadActionsLength = Long.MIN_VALUE;
        actionsReadFailedLogged = false;

        // 上一次开机残留的操作: 直接删掉, 绝对不能执行.
        if (Math.abs(actions.bootTimeMs - RuntimeFiles.bootTimeMs()) > RuntimeFiles.BOOT_TIME_TOLERANCE_MS) {
            file.delete();
            lastActionsModified = Long.MIN_VALUE;
            lastActionsLength = Long.MIN_VALUE;
            return false;
        }

        // 序号非法 (手改文件 / long 溢出): 删掉并重建基线, 否则之后所有合法操作都会被判成「旧序号」.
        if (!isSeqValid(actions.seq)) {
            lastExecutedSeq = 0L;
            Log.w("手动操作文件序号非法 (seq=" + actions.seq + "), 已删除并重置基线");
            file.delete();
            lastActionsModified = Long.MIN_VALUE;
            lastActionsLength = Long.MIN_VALUE;
            return false;
        }

        // 启动基线已经在 initializeActionBaseline() 里登记过, 这里只执行更新的批次.
        if (actions.seq <= lastExecutedSeq) {
            file.delete();
            lastActionsModified = Long.MIN_VALUE;
            lastActionsLength = Long.MIN_VALUE;
            return false;
        }

        lastExecutedSeq = actions.seq;
        boolean executed = false;
        StringBuilder messages = new StringBuilder();

        if (actions.actions != null) {
            for (RuntimeAction action : actions.actions) {
                if (action == null || action.type == null)
                    continue;

                String message;
                try {
                    message = execute(action);
                } catch (Throwable throwable) {
                    message = "执行失败: " + throwable.getClass().getSimpleName();
                    Log.w("手动冻结操作异常: " + throwable);
                }
                executed = true;
                if (message != null && !message.isEmpty()) {
                    if (messages.length() > 0)
                        messages.append("; ");
                    messages.append(message);
                }
            }
        }

        lastActionAtMs = System.currentTimeMillis();
        lastActionMessage = messages.length() == 0 ? "没有可执行的操作" : messages.toString();
        Log.i("执行 App 手动操作: " + lastActionMessage);
        file.delete();
        lastActionsModified = Long.MIN_VALUE;
        lastActionsLength = Long.MIN_VALUE;
        return executed;
    }

    private static void logBadActionsOnce(long modified, long length, String message) {
        if (modified == lastBadActionsModified && length == lastBadActionsLength)
            return;
        lastBadActionsModified = modified;
        lastBadActionsLength = length;
        actionsReadFailedLogged = true;
        Log.w(message);
    }

    private static String execute(RuntimeAction action) {
        AppRecord appRecord = AppService.get(action.packageName, action.userId);
        if (appRecord == null)
            return "找不到应用 " + action.packageName;

        switch (action.type) {
            case RuntimeAction.TYPE_FREEZE_APP:
                return freezeApp(appRecord);
            case RuntimeAction.TYPE_THAW_APP: {
                boolean changed = FreezerService.thaw(appRecord);
                if (FreezerService.hasFrozenProcess(appRecord))
                    return "解冻未完成，仍有进程保持冻结: " + appRecord.getPackageNameWithUser();
                return changed
                        ? "已解冻 " + appRecord.getPackageNameWithUser()
                        : appRecord.getPackageNameWithUser() + " 当前没有冻结";
            }
            case RuntimeAction.TYPE_FREEZE_PID:
                return freezePid(appRecord, action);
            case RuntimeAction.TYPE_THAW_PID:
                return thawPid(appRecord, action);
            default:
                return "未知操作类型 " + action.type;
        }
    }

    private static String freezeApp(AppRecord appRecord) {
        String name = appRecord.getPackageNameWithUser();
        if (appRecord.isProtected())
            return "系统应用 / 内置保护应用不允许冻结: " + name;
        // v1.2.3: 白名单绝对不冻, 手动也不能绕过.
        if (appRecord.isWhiteListed())
            return "白名单应用不允许冻结 (含子进程): " + name;

        AppOptions options = AppConfigs.getOptions(appRecord.getPackageName(), appRecord.getUserId());
        if (!options.enabled)
            return "该应用已设置为「不冻结」: " + name;
        boolean forceGoogle = options.allowFreezeGoogle
                && CommonConstants.isGoogleFamily(appRecord.getPackageName());

        AppState appState = appRecord.getAppState();
        if (appState != null) {
            if (appState.isVisible())
                return "应用正在前台, 已阻止冻结: " + name;
            if (appState.isOverlay())
                return "应用正在显示悬浮窗, 已阻止冻结: " + name;
            if (FreezerService.isBubbleProtected(appState))
                return "应用有气泡小窗, 已阻止冻结: " + name;
            if (appState.isAudio() && options.keepAudio)
                return "应用正在后台播放音频, 按设置不冻结: " + name;
            // 定位 / 录音 / VPN 保护以前是写死的, 现在跟自动冻结一样按应用选项控制
            // (2.0.0 起默认全部关闭, 要豁免得用户自己打开); 允许冻结 Google 服务时仍然跳过这三项.
            if (!forceGoogle && appState.isRecording() && options.keepRecording)
                return "应用正在录音, 按设置不冻结: " + name;
            if (!forceGoogle && appState.isLocation() && options.keepLocation)
                return "应用正在使用定位, 按设置不冻结: " + name;
            if (!forceGoogle && appState.isVpn() && options.keepVpn)
                return "应用正在使用 VPN, 按设置不冻结: " + name;
            // 网速豁免: 与自动冻结共用同一套判断, 避免出现「自动冻结会延后、手动冻结却把下载打断」.
            if (FreezerService.isNetworkSpeedExempt(options, appState))
                return "应用网速 " + (appState.getNetworkSpeedBps() / 1024L) + " KB/s 达到阈值 "
                        + FreezerService.getNetworkSpeedThresholdKbps() + " KB/s, 按设置跳过冻结: " + name;
        }

        FreezerService.freezer(appRecord);

        if (appRecord.isFrozen())
            return "已冻结 " + name;

        boolean anyFrozen = false;
        boolean allExcluded = true;
        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord == null || processRecord.isDeathProcess())
                continue;
            if (processRecord.isFrozen())
                anyFrozen = true;
            if (FreezerService.shouldFreezeProcess(appRecord, options, processRecord.getProcessName()))
                allExcluded = false;
        }
        if (anyFrozen)
            return "已部分冻结 " + name;
        if (allExcluded)
            return "进程规则排除了全部进程, 没有可冻结的进程: " + name;
        return "没有可冻结的进程: " + name;
    }

    private static String freezePid(AppRecord appRecord, RuntimeAction action) {
        int pid = action.pid;
        String name = appRecord.getPackageNameWithUser();
        if (appRecord.isProtected())
            return "系统应用 / 内置保护应用不允许冻结: " + name;
        // v1.2.3: 白名单绝对不冻, 子进程手动也不能冻.
        if (appRecord.isWhiteListed())
            return "白名单应用不允许冻结任何进程 (含子进程): " + name;

        AppOptions options = AppConfigs.getOptions(appRecord.getPackageName(), appRecord.getUserId());
        if (!options.enabled)
            return "该应用已设置为「不冻结」: " + name;
        boolean forceGoogle = options.allowFreezeGoogle
                && CommonConstants.isGoogleFamily(appRecord.getPackageName());

        AppState appState = appRecord.getAppState();
        if (appState != null) {
            if (appState.isVisible())
                return "应用正在前台, 已阻止冻结进程 " + pid;
            if (appState.isOverlay())
                return "应用正在显示悬浮窗, 已阻止冻结进程 " + pid;
            if (FreezerService.isBubbleProtected(appState))
                return "应用有气泡小窗, 已阻止冻结进程 " + pid;
            if (appState.isAudio() && options.keepAudio)
                return "应用正在后台播放音频, 按设置不冻结进程 " + pid;
            // 与 freezeApp 保持一致: 三项保护改为按应用选项控制.
            if (!forceGoogle && appState.isRecording() && options.keepRecording)
                return "应用正在录音, 按设置不冻结进程 " + pid;
            if (!forceGoogle && appState.isLocation() && options.keepLocation)
                return "应用正在使用定位, 按设置不冻结进程 " + pid;
            if (!forceGoogle && appState.isVpn() && options.keepVpn)
                return "应用正在使用 VPN, 按设置不冻结进程 " + pid;
            // 网速豁免: 与自动冻结共用同一套判断.
            if (FreezerService.isNetworkSpeedExempt(options, appState))
                return "应用网速 " + (appState.getNetworkSpeedBps() / 1024L) + " KB/s 达到阈值 "
                        + FreezerService.getNetworkSpeedThresholdKbps() + " KB/s, 按设置跳过冻结进程 " + pid;
        }

        ProcessRecord target = findProcess(appRecord, pid);
        if (target == null)
            return "进程 " + pid + " 已经退出";

        // 手动冻结也不能绕过进程规则: 否则下一个 tick 的 reconcile 会立刻把它解冻,
        // 用户只会看到「已冻结」的提示但状态马上又变回未冻结.
        if (!FreezerService.shouldFreezeProcess(appRecord, options, target.getProcessName())) {
            String rule = options.processMode == AppOptions.PROCESS_MODE_ONLY ? "只冻选中" : "排除选中";
            return "进程规则「" + rule + "」排除了该进程, 请先调整规则再手动冻结";
        }

        // 校验 pid 没有被系统复用给别的进程 (状态文件里带的 startTime 是冻结时的快照).
        if (action.startTime > 0L) {
            long currentStartTime = ProcessStat.getStartTime(pid);
            if (currentStartTime <= 0L)
                return "无法确认进程 " + pid + " 的身份，请刷新进程列表后重试";
            if (currentStartTime != action.startTime)
                return "进程 " + pid + " 已经重启 (pid 被复用), 请刷新后重试";
        }

        if (target.isFrozen())
            return "进程 " + pid + " 已经是冻结状态";

        if (!FreezerService.freezeProcess(target))
            return "写入 cgroup.freeze 失败 (进程可能已退出): " + pid;

        target.setFrozen(true);
        // 只有全部存活进程都冻结了才把应用标记为已冻结, 部分冻结靠进程列表展示;
        // 变成「全部冻结」时这里会补上报系统.
        FreezerService.updateReportedState(appRecord);
        Log.i("手动冻结进程: " + name + " pid=" + pid);

        // 这里不通知系统「整个 uid 冻结」, 也不动闹钟 / 网络: 手动操作只改进程状态,
        // 避免系统按整个应用冻结去调度. (如果之后全部进程都冻结, reconcile 会补上报.)
        return appRecord.isFrozen() ? "已冻结进程 " + pid + " (应用已全部冻结)" : "已冻结进程 " + pid;
    }

    private static String thawPid(AppRecord appRecord, RuntimeAction action) {
        int pid = action.pid;
        String name = appRecord.getPackageNameWithUser();
        ProcessRecord target = findProcess(appRecord, pid);
        if (target == null)
            return "进程 " + pid + " 已经退出";
        if (action.startTime > 0L) {
            long currentStartTime = ProcessStat.getStartTime(pid);
            if (currentStartTime <= 0L)
                return "无法确认进程 " + pid + " 的身份，请刷新进程列表后重试";
            if (currentStartTime != action.startTime)
                return "进程 " + pid + " 已经重启 (pid 被复用), 请刷新后重试";
        }
        if (!target.isFrozen())
            return "进程 " + pid + " 当前没有冻结";

        if (!FreezerService.thawProcess(target))
            return "解冻失败，进程仍保持冻结状态: " + pid;
        // 解冻后如果不再「全部冻结」, 这里会补上报 unfrozen.
        FreezerService.updateReportedState(appRecord);

        Log.i("手动解冻进程: " + name + " pid=" + pid);
        return "已解冻进程 " + pid;
    }

    private static ProcessRecord findProcess(AppRecord appRecord, int pid) {
        if (pid <= 0)
            return null;
        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord == null || processRecord.isDeathProcess())
                continue;
            if (processRecord.getPid() == pid)
                return processRecord;
        }
        return null;
    }

    /** 一次内存采样的结果: 采样时刻 (elapsedRealtime)、量化后的字节数与是否近似值. */
    private static final class MemorySample {
        private final long sampledAtMs;
        private final long bytes;
        private final boolean approx;

        private MemorySample(long sampledAtMs, long bytes, boolean approx) {
            this.sampledAtMs = sampledAtMs;
            this.bytes = bytes;
            this.approx = approx;
        }
    }
}
