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

    /**
     * 一个应用的唤醒记录: 最近一次解冻请求 + 最近一次「冻结状态下被唤醒」.
     *
     * <p>v1 真机日志暴露的问题: 网络包把冻结中的微信唤醒后, 6 秒后一次
     * ContentProvider 查询的解冻请求 (当时已非冻结) 覆盖了登记, 通知日志里
     * 只剩查询来源, 丢了真正的冻结唤醒来源. 所以两组分开存: last 每次更新,
     * frozen 只被 wasFrozen 的记录更新, 非冻结解冻请求不覆盖它.
     */
    private static final class Entry {
        WakeInfo last;
        WakeInfo frozen;
    }

    /** key = 包名#userId (与 AppConfigs.key 同格式, 精确到用户, 分身不串). */
    private static final Map<String, Entry> WAKES = new LinkedHashMap<>();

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
     * 记录一次临时解冻唤醒. last 每次更新; frozen 只被 wasFrozen 的记录更新.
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
            String k = key(packageName, userId);
            Entry entry = WAKES.remove(k);
            if (entry == null)
                entry = new Entry();
            WakeInfo info = new WakeInfo(nowMs, reason == null ? "" : reason, windowMs, wasFrozen);
            entry.last = info;
            if (wasFrozen)
                entry.frozen = info;
            // remove+put 让条目移到队尾, 淘汰时先淘汰最久没更新的.
            WAKES.put(k, entry);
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
        return recentInternal(packageName, userId, nowMs, false);
    }

    /**
     * 查询某应用最近一次「冻结状态下被唤醒」; 没有或已过期返回 null.
     * 这是通知横幅诊断真正关心的来源 (如 ReKernel-X 网络包唤醒),
     * 不会被后续非冻结状态的解冻请求覆盖.
     */
    public static WakeInfo recentFrozen(String packageName, int userId, long nowMs) {
        return recentInternal(packageName, userId, nowMs, true);
    }

    private static WakeInfo recentInternal(String packageName, int userId, long nowMs,
                                           boolean frozenOnly) {
        if (packageName == null || packageName.isEmpty() || nowMs < 0L)
            return null;
        synchronized (WAKES) {
            String k = key(packageName, userId);
            Entry entry = WAKES.get(k);
            if (entry == null)
                return null;
            WakeInfo info = frozenOnly ? entry.frozen : entry.last;
            if (info == null)
                return null;
            if (nowMs - info.atMs > RETENTION_MS) {
                // 只清过期的那一组; 另一组还在保留期内时条目保留.
                if (frozenOnly)
                    entry.frozen = null;
                else
                    entry.last = null;
                if (entry.last == null && entry.frozen == null)
                    WAKES.remove(k);
                return null;
            }
            return info;
        }
    }

    private static void cleanupExpiredLocked(long nowMs) {
        Iterator<Map.Entry<String, Entry>> it = WAKES.entrySet().iterator();
        while (it.hasNext()) {
            Entry entry = it.next().getValue();
            if (entry.last != null && nowMs - entry.last.atMs > RETENTION_MS)
                entry.last = null;
            if (entry.frozen != null && nowMs - entry.frozen.atMs > RETENTION_MS)
                entry.frozen = null;
            if (entry.last == null && entry.frozen == null)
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
