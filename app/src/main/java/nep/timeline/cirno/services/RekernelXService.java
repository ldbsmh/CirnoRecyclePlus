package nep.timeline.cirno.services;

import android.os.Process;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import cn.myflv.kernel.ReKernelX;
import cn.myflv.kernel.ReKernelXCallback;
import nep.timeline.cirno.configs.checkers.AppConfigs;
import nep.timeline.cirno.configs.settings.AppOptions;
import nep.timeline.cirno.entity.AppRecord;
import nep.timeline.cirno.log.Log;
import nep.timeline.cirno.threads.Handlers;
import nep.timeline.cirno.virtuals.ProcessRecord;

/**
 * ReKernel-X (Generic Netlink 协议族 rekernel_x2) 接入.
 *
 * <p>替换原来只支持原版 ReKernel 文本协议的 {@link BinderService}:
 * <ul>
 *     <li>Binder: 冻结进程收到同步 Binder / 缓存耗尽 -> 临时解冻目标 UID</li>
 *     <li>Network: 被监控 UID 收到入站包 -> 推送唤醒窗口 (遵循 {@link AppOptions#wakeOnPush})</li>
 *     <li>Signal: 冻结进程收到 SIGKILL 等 -> 仅记录日志, 不强行解冻 (进程已在死亡路径上)</li>
 * </ul>
 *
 * <p>连接失败时由调用方回退到旧的 {@link BinderService}. 协议细节见 ReKernel-X LKM-Source/rkx.h.
 */
public class RekernelXService {
    /** 回调里禁止做重活, 全部丢给 ReKernel handler 线程. */
    private static void post(Runnable runnable) {
        Handlers.rekernel.post(runnable);
    }

    /** Binder 唤醒窗口, 与 ReKernel 原实现保持一致. */
    private static final long BINDER_UNFREEZE_MS = 3000L;
    /** 网络唤醒窗口, 与 push 广播解冻保持一致. */
    private static final long NETWORK_UNFREEZE_MS = 15000L;

    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    private static volatile boolean connected = false;

    /** 已下发 addMonitorNet 的 UID, 避免重复注册. */
    private static final Set<Integer> MONITORED_UIDS = ConcurrentHashMap.newKeySet();

    /**
     * 同一个 UID 的网络唤醒最小间隔.
     *
     * <p>被冻结的聊天 / 长连接应用可能每几秒就收到心跳包, 每次都解冻 15 秒会让它永远冻不住;
     * 这里按 UID 节流, 一个窗口内只处理第一条入站包. 窗口本身仍是 {@link #NETWORK_UNFREEZE_MS}.
     */
    private static final long NETWORK_THROTTLE_MS = 5000L;
    /** uid -> 上一次处理网络事件的时间 (elapsedRealtime). */
    private static final Map<Integer, Long> LAST_NETWORK_MS = new ConcurrentHashMap<>();

    public static boolean isConnected() {
        return connected;
    }

    /** 当前已注册网络监控的 UID 数量 (首页状态显示用). */
    public static int monitoredUidCount() {
        return MONITORED_UIDS.size();
    }

    /**
     * 该应用是否要通过 ReKernel-X 内核网络包唤醒.
     *
     * <p>必须是「收到推送时解冻」(wakeOnPush) 和「ReKernel-X 网络包唤醒」(wakeOnKernelNet)
     * 同时打开, 并且应用参与自动冻结、非保护. wakeOnKernelNet 默认关: 内核网络事件非常频繁
     * (任何入站包, 包括 0 字节的 ACK), 默认开会让所有被冻结应用几乎永远冻不住.
     */
    private static boolean shouldMonitor(AppRecord appRecord) {
        if (appRecord == null || appRecord.isProtected())
            return false;
        int uid = appRecord.getUid();
        // 系统 UID (shell 2000 / 系统 1000 / 1001 等) 不参与, 它们的入站包很多且不是推送.
        if (uid < Process.FIRST_APPLICATION_UID)
            return false;
        String packageName = appRecord.getPackageName();
        if (packageName == null || packageName.isEmpty())
            return false;
        if (!AppConfigs.isFreezeEnabled(packageName, appRecord.getUserId()))
            return false;
        AppOptions options = AppConfigs.getOptions(packageName, appRecord.getUserId());
        return options != null && options.wakeOnPush && options.wakeOnKernelNet;
    }

    /** 兼容旧代码: 替代 {@link BinderService#received}. */
    public static boolean isReceived() {
        return connected;
    }

    public static void start() {
        if (!STARTED.compareAndSet(false, true))
            return;

        Thread thread = new Thread(() -> {
            try {
                if (!ReKernelX.connect()) {
                    Log.e("RekernelX: 无法连接内核 (未安装 ReKernel-X 内核模块?)");
                    return;
                }

                ReKernelX.setCallback(new ReKernelXCallback() {
                    @Override
                    public void binder(int binderType, int oneway, int fromUid, int fromPid,
                                       int targetUid, int targetPid, String rpcName, int code) {
                        if (!BinderWakePolicy.shouldHandleEvent(oneway, binderType, BINDER_FREE_BUFFER_FULL))
                            return;
                        String typeName = binderType == BINDER_REPLY ? "REPLY"
                                : binderType == BINDER_FREE_BUFFER_FULL ? "FREE_BUFFER_FULL" : "TRANSACTION";
                        post(() -> onBinder(targetUid, targetPid, fromUid, fromPid,
                                (oneway == 1 ? "ASYNC" : "SYNC"), typeName, rpcName, code));
                    }

                    @Override
                    public void signal(int signal, int killerUid, int killerPid, int dstUid, int dstPid) {
                        post(() -> onSignal(signal, killerUid, killerPid, dstUid, dstPid));
                    }

                    @Override
                    public void network(int proto, int targetUid, int dataLen) {
                        post(() -> onNetwork(proto, targetUid, dataLen));
                    }
                });

                connected = true;
                Log.i("RekernelX: 已连接 rekernel_x2 通道");

                // 补登记已经存在且开启推送唤醒的应用.
                syncMonitoredUids();

                // 阻塞直到 disconnect / 内核模块卸载.
                ReKernelX.pollEvent();
                connected = false;
                Log.w("RekernelX: pollEvent 退出, 通道已断开");
            } catch (Throwable throwable) {
                connected = false;
                Log.e("RekernelX", throwable);
            }
        }, "RekernelX-Event");
        thread.start();
    }

    public static void stop() {
        if (!connected)
            return;
        connected = false;
        try {
            ReKernelX.disconnect();
        } catch (Throwable throwable) {
            Log.e("RekernelX disconnect", throwable);
        }
    }

    private static void onBinder(int targetUid, int targetPid, int fromUid, int fromPid,
                                 String mode, String typeName, String rpcName, int code) {
        handleBinderWakeEvent(targetUid, targetPid,
                "内核Binder(" + mode + "), 类型: " + typeName + " " + rpcName + "#" + code
                        + " from=" + fromUid + "/" + fromPid);
    }

    /** 旧 ReKernel 文本协议不提供可靠 targetPid，保留按 UID 处理的兼容入口。 */
    public static void handleBinderWakeEvent(int targetUid, String reason) {
        handleBinderWakeEvent(targetUid, 0, reason);
    }

    /** ReKernel-X 与旧 ReKernel 回退通道共用同一套 Binder 唤醒策略。 */
    public static void handleBinderWakeEvent(int targetUid, int targetPid, String reason) {
        int applicationUid = targetUid;
        if (targetPid > 0) {
            // Binder 内核事件携带的是运行 UID；隔离进程的运行 UID 与 ApplicationInfo.uid
            // 不同。通过 AMS 当前 PID 记录映射回所属应用 UID，同时拒绝已退出 / 已复用的 PID。
            ProcessRecord target;
            try {
                target = ProcessService.getProcessRecordByPid(targetPid);
            } catch (Throwable throwable) {
                Log.w("ReKernel-X: Binder target PID 查询失败 pid=" + targetPid + " error=" + throwable);
                return;
            }
            if (target == null) {
                Log.d("ReKernel-X: 丢弃过期 Binder 事件 targetUid=" + targetUid
                        + " targetPid=" + targetPid + " reason=PROCESS_NOT_TRACKED");
                return;
            }
            applicationUid = BinderWakePolicy.resolveApplicationUid(targetUid, targetPid,
                    target.getRunningUid(), target.getUid());
            if (applicationUid <= 0) {
                Log.w("ReKernel-X: 丢弃 Binder PID 身份不匹配 targetUid=" + targetUid
                        + " targetPid=" + targetPid + " currentUid=" + target.getRunningUid());
                return;
            }
        }

        List<AppRecord> appRecords = AppService.getByUid(applicationUid);
        if (appRecords == null || appRecords.isEmpty())
            return;

        boolean hasFrozenState = false;
        for (AppRecord appRecord : appRecords) {
            if (appRecord != null && (appRecord.isFrozen() || appRecord.isReportedFrozen()
                    || FreezerService.hasFrozenOrPendingThawProcess(appRecord))) {
                hasFrozenState = true;
                break;
            }
        }

        long now = android.os.SystemClock.elapsedRealtime();
        if (!BinderWakePolicy.shouldDispatch(applicationUid, now, hasFrozenState, BINDER_UNFREEZE_MS)) {
            return;
        }

        for (AppRecord appRecord : appRecords) {
            if (appRecord == null)
                continue;
            FreezerService.temporaryUnfreezeIfNeed(appRecord, reason, BINDER_UNFREEZE_MS);
        }
        Log.d("ReKernel-X: Binder 唤醒已派发 eventUid=" + targetUid
                + " appUid=" + applicationUid + " targetPid=" + targetPid
                + " frozenBefore=" + hasFrozenState + " window=" + BINDER_UNFREEZE_MS + "ms");
    }

    private static void onSignal(int signal, int killerUid, int killerPid, int dstUid, int dstPid) {
        // 目标进程已经在被杀路径上, 解冻只会白费功夫; 这里只记录, 方便排查「应用被杀」.
        Log.d("RekernelX: 冻结进程收到信号 " + signal + ", killer=" + killerUid + "/" + killerPid
                + ", dst=" + dstUid + "/" + dstPid);
    }

    private static void onNetwork(int proto, int targetUid, int dataLen) {
        long now = android.os.SystemClock.elapsedRealtime();
        Long last = LAST_NETWORK_MS.get(targetUid);
        if (last != null && now - last < NETWORK_THROTTLE_MS)
            return;
        LAST_NETWORK_MS.put(targetUid, now);

        List<AppRecord> appRecords = AppService.getByUid(targetUid);
        if (appRecords == null || appRecords.isEmpty())
            return;
        for (AppRecord appRecord : appRecords) {
            if (!shouldMonitor(appRecord))
                continue;
            // 只对当前确实冻结的应用解冻; 没冻结的应用收到包不需要任何动作,
            // 否则会不断往 FreezerHandler 塞「重新安排冻结」消息.
            if (!appRecord.isFrozen() && !FreezerService.hasFrozenOrPendingThawProcess(appRecord))
                continue;
            String packageName = appRecord.getPackageName();
            Log.i("RekernelX: " + packageName + " 收到入站网络包 ("
                    + (proto == ReKernelXCallback.PROTO_IPV4 ? "IPv4" : "IPv6") + ", " + dataLen
                    + "B), 按「ReKernel-X 网络包唤醒」处理 " + (NETWORK_UNFREEZE_MS / 1000) + " 秒");
            FreezerService.temporaryUnfreezeIfNeed(appRecord,
                    "内核网络(" + (proto == ReKernelXCallback.PROTO_IPV4 ? "IPv4" : "IPv6") + ", " + dataLen + "B) 来源可能推送",
                    NETWORK_UNFREEZE_MS);
            FreezerService.holdFreezeForPackage(packageName, appRecord.getUserId(), NETWORK_UNFREEZE_MS);
        }
    }

    /** 按当前应用配置补登记 / 注销网络监控 UID. 可随时重复调用 (幂等). */
    public static void syncMonitoredUids() {
        if (!connected)
            return;
        Set<Integer> desired = new HashSet<>();
        for (AppRecord appRecord : AppService.getAll()) {
            if (shouldMonitor(appRecord))
                desired.add(appRecord.getUid());
        }
        int added = 0, removed = 0;
        for (Integer uid : desired) {
            if (MONITORED_UIDS.contains(uid))
                continue;
            if (addMonitor(uid)) {
                MONITORED_UIDS.add(uid);
                added++;
            }
        }
        for (Integer uid : new HashSet<>(MONITORED_UIDS)) {
            if (!desired.contains(uid)) {
                MONITORED_UIDS.remove(uid);
                removed++;
                delMonitor(uid);
            }
        }
        if (added > 0 || removed > 0)
            Log.i("RekernelX: 网络监控 UID 更新, 新增 " + added + " 个, 注销 " + removed
                    + " 个, 当前共 " + MONITORED_UIDS.size() + " 个");
    }

    private static boolean addMonitor(int uid) {
        try {
            return ReKernelX.addMonitorNet(uid);
        } catch (Throwable throwable) {
            Log.e("RekernelX addMonitorNet " + uid, throwable);
            return false;
        }
    }

    private static void delMonitor(int uid) {
        try {
            ReKernelX.delMonitorNet(uid);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 新应用注册 / 选项变更后调用: 单个 UID 的增量更新, 不用全表扫描.
     *
     * <p>调用方可能是 Freezer 线程 / hook 线程, 这里只做一次 post, 不在调用线程上做
     * getByUid / 配置读取 / netlink 发送.
     */
    public static void onAppUidChanged(int uid) {
        if (!connected || uid <= Process.SYSTEM_UID)
            return;
        post(() -> onAppUidChangedLocked(uid));
    }

    private static void onAppUidChangedLocked(int uid) {
        if (!connected || uid < Process.FIRST_APPLICATION_UID)
            return;
        boolean needed = false;
        List<AppRecord> records = AppService.getByUid(uid);
        if (records != null) {
            for (AppRecord appRecord : records) {
                if (shouldMonitor(appRecord)) {
                    needed = true;
                    break;
                }
            }
        }
        if (needed) {
            if (MONITORED_UIDS.add(uid)) {
                if (addMonitor(uid))
                    Log.i("RekernelX: 新增网络监控 UID " + uid);
                else
                    MONITORED_UIDS.remove(uid);
            }
        } else if (MONITORED_UIDS.remove(uid)) {
            Log.i("RekernelX: 注销网络监控 UID " + uid);
            delMonitor(uid);
        }
    }
}
