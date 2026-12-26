package nep.timeline.cirno.services;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 「最近唤醒」登记表: 只为通知横幅诊断服务, 不参与任何冻结/解冻判定.
 *
 * <p>背景: 冻结应用经推送 / ReKernel-X 唤醒后几分钟才收到通知、且丢失横幅只剩状态栏图标.
 * 诊断 hook 需要知道「这条通知的应用最近是不是被临时解冻唤醒过、多久前、什么原因」,
 * 才能把通知发布状态和唤醒链路对上. 这里在临时解冻的中央入口顺手记一笔.
 *
 * <p>纯 Java 实现 (时间由调用方传入 elapsedRealtime), 便于单测. 登记表有界:
 * 超过 {@link #RETENTION_MS} 的记录在读写时清理, 条数超过上限时淘汰最旧的.
 */
public final class NotificationWakeRegistry {
    /** 诊断关注窗口: 唤醒后 15 分钟内的通知都算相关. */
    public static final long RETENTION_MS = 15L * 60L * 1000L;

    /** 登记表条数上限, 防异常包名刷爆内存; 正常设备参与冻结的应用远少于此. */
    static final int MAX_ENTRIES = 512;

    /** 一次临时解冻唤醒的记录. */
    public static final class WakeInfo {
        /** 唤醒时刻 (elapsedRealtime). */
        public final long atMs;
        /** 唤醒原因 (与解冻日志里的 reason 一致, 如 MESSAGE PUSH / 内核网络...). */
        public final String reason;
        /** 本次唤醒窗口时长 (毫秒). */
        public final long windowMs;
        /** 唤醒入口处应用是否处于冻结/已上报冻结/待解冻状态 (区分真解冻与空转调用). */
        public final boolean wasFrozen;

        WakeInfo(long atMs, String reason, long windowMs, boolean wasFrozen) {
            this.atMs = atMs;
            this.reason = reason;
            this.windowMs = windowMs;
            this.wasFrozen = wasFrozen;
        }
    }

    /** key = 包名#userId (与 AppConfigs.key 同格式, 精确到用户, 分身不串). */
    private static final Map<String, WakeInfo> WAKES = new LinkedHashMap<>();

    /**
     * 上次全表清理时刻. record() 会被 temporaryUnfreezeFast 调用, 那条路径跑在
     * WindowManager 等系统锁里, 不能每次都全表迭代; 清理限频到 60 秒一次,
     * 单条过期由 recent() 查询时处理, 条数上限仍每次强制.
     */
    private static long lastCleanupMs = 0L;

    private NotificationWakeRegistry() {
    }

    private static String key(String packageName, int userId) {
        return packageName + "#" + userId;
    }

    /**
     * 记录一次临时解冻唤醒. 同一应用只保留最近一次.
     *
     * <p>调用方是解冻热路径, 这里只做一次 map 写入和过期清理, 不打日志、不做 I/O.
     */
    public static void record(String packageName, int userId, String reason,
                              long windowMs, boolean wasFrozen, long nowMs) {
        if (packageName == null || packageName.isEmpty() || nowMs < 0L)
            return;
        synchronized (WAKES) {
            if (nowMs - lastCleanupMs >= 60_000L || WAKES.size() >= MAX_ENTRIES) {
                cleanupExpiredLocked(nowMs);
                lastCleanupMs = nowMs;
            }
            // remove+put 让条目移到队尾, 淘汰时先淘汰最久没更新的.
            WAKES.remove(key(packageName, userId));
            WAKES.put(key(packageName, userId),
                    new WakeInfo(nowMs, reason == null ? "" : reason, windowMs, wasFrozen));
            while (WAKES.size() > MAX_ENTRIES) {
                Iterator<String> it = WAKES.keySet().iterator();
                if (!it.hasNext())
                    break;
                it.next();
                it.remove();
            }
        }
    }

    /**
     * 查询某应用最近一次唤醒; 没有记录或已超过 {@link #RETENTION_MS} 返回 null.
     */
    public static WakeInfo recent(String packageName, int userId, long nowMs) {
        if (packageName == null || packageName.isEmpty() || nowMs < 0L)
            return null;
        synchronized (WAKES) {
            WakeInfo info = WAKES.get(key(packageName, userId));
            if (info == null)
                return null;
            if (nowMs - info.atMs > RETENTION_MS) {
                WAKES.remove(key(packageName, userId));
                return null;
            }
            return info;
        }
    }

    private static void cleanupExpiredLocked(long nowMs) {
        Iterator<Map.Entry<String, WakeInfo>> it = WAKES.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, WakeInfo> entry = it.next();
            if (nowMs - entry.getValue().atMs > RETENTION_MS)
                it.remove();
        }
    }

    /** 单测用: 清空登记表. */
    static void resetForTests() {
        synchronized (WAKES) {
            WAKES.clear();
            lastCleanupMs = 0L;
        }
    }

    /** 单测用: 当前条数. */
    static int sizeForTests() {
        synchronized (WAKES) {
            return WAKES.size();
        }
    }
}
