package nep.timeline.cirno.hooks.android.notification;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 通知横幅诊断的纯逻辑: 参数形状解析、相关性判定、横幅门推测、见过/突发登记.
 *
 * <p>不依赖 Android 类 (通知字段由 hook 层读好再传入), 便于单测.
 * 这里的一切都只是「记录和推测」, 不改变任何通知或冻结行为.
 */
final class NotificationDiagPolicy {
    /** NotificationManager.IMPORTANCE_HIGH: 横幅要求渠道重要性至少到这一档. */
    static final int IMPORTANCE_HIGH = 4;
    /** 渠道重要性未知时的哨兵值. */
    static final int IMPORTANCE_UNKNOWN = -1;
    /** when 年龄超过这个秒数, 推测应用在按历史/补收消息处理. */
    static final long WHEN_STALE_SEC = 120L;
    /** 同包 60 秒内此前已记录条数达到这个值, 推测可能撞上通知 cooldown/限流. */
    static final int BURST_PRIOR_COUNT = 2;

    // Notification.GROUP_ALERT_* 取值 (公开常量, 这里写死避免依赖 Android 类).
    static final int GROUP_ALERT_ALL = 0;
    static final int GROUP_ALERT_SUMMARY = 1;
    static final int GROUP_ALERT_CHILDREN = 2;

    private NotificationDiagPolicy() {
    }

    // ---------------------------------------------------------------- 参数形状

    /**
     * 通知入队方法的参数位置. 各 Android 版本 / ROM 签名不同, 按类型扫描推断:
     * <ul>
     *     <li>{@code enqueueNotificationWithTag(pkg, opPkg, tag, id, notification, userId)}</li>
     *     <li>旧签名 {@code enqueueNotificationWithTag(pkg, tag, id, notification, userId)}</li>
     *     <li>{@code enqueueNotificationInternal(pkg, opPkg, callingUid, callingPid, tag, id,
     *         notification, userId, postSilently, ...)} 及增减尾部参数的变体</li>
     * </ul>
     * 规则: Notification 参数之前的最后一个 int 是 id, 再之前的 int 依次是 callingUid/callingPid;
     * Notification 之后的第一个 int 是 userId; 之前的 String 依次是 pkg / opPkg / tag
     * (只有 2 个 String 时是 pkg/tag, opPkg 未知). 找不到 Notification 参数时返回 null.
     */
    static final class ArgShape {
        int pkgIdx = -1;
        int opPkgIdx = -1;
        int tagIdx = -1;
        int idIdx = -1;
        int notificationIdx = -1;
        int userIdx = -1;
        int callingUidIdx = -1;
        int callingPidIdx = -1;
    }

    static ArgShape parseArgShape(String[] paramTypeNames) {
        if (paramTypeNames == null)
            return null;
        int notificationIdx = -1;
        for (int i = 0; i < paramTypeNames.length; i++) {
            String name = paramTypeNames[i];
            if (name != null && (name.equals("android.app.Notification")
                    || name.endsWith(".Notification"))) {
                notificationIdx = i;
                break;
            }
        }
        if (notificationIdx < 0)
            return null;

        ArgShape shape = new ArgShape();
        shape.notificationIdx = notificationIdx;

        List<Integer> stringsBefore = new ArrayList<>();
        List<Integer> intsBefore = new ArrayList<>();
        for (int i = 0; i < notificationIdx; i++) {
            String name = paramTypeNames[i];
            if ("java.lang.String".equals(name))
                stringsBefore.add(i);
            else if ("int".equals(name) || "java.lang.Integer".equals(name))
                intsBefore.add(i);
        }
        if (!stringsBefore.isEmpty())
            shape.pkgIdx = stringsBefore.get(0);
        if (stringsBefore.size() >= 3) {
            shape.opPkgIdx = stringsBefore.get(1);
            shape.tagIdx = stringsBefore.get(stringsBefore.size() - 1);
        } else if (stringsBefore.size() == 2) {
            shape.tagIdx = stringsBefore.get(1);
        }
        if (!intsBefore.isEmpty()) {
            shape.idIdx = intsBefore.get(intsBefore.size() - 1);
            if (intsBefore.size() >= 3) {
                shape.callingUidIdx = intsBefore.get(intsBefore.size() - 3);
                shape.callingPidIdx = intsBefore.get(intsBefore.size() - 2);
            }
        }
        for (int i = notificationIdx + 1; i < paramTypeNames.length; i++) {
            String name = paramTypeNames[i];
            if ("int".equals(name) || "java.lang.Integer".equals(name)) {
                shape.userIdx = i;
                break;
            }
        }
        return shape;
    }

    // ---------------------------------------------------------------- 目标 uid

    /** 渠道查询结果: 查到渠道. */
    static final String CHANNEL_LOOKUP_OK = "ok";
    /** 渠道查询结果: 反射调用成功但返回 null (渠道不存在或 uid 对不上). */
    static final String CHANNEL_LOOKUP_NULL = "null";
    /** 渠道查询结果: 反射失败/被权限拒绝/没有可用入口. */
    static final String CHANNEL_LOOKUP_FAILED = "failed";
    /** 渠道查询结果: 没查 (无 channelId 或目标 uid 未知). */
    static final String CHANNEL_LOOKUP_SKIPPED = "skipped";

    /**
     * 选查渠道用的目标应用 uid.
     *
     * <p>v1 bug: PreferencesHelper.getNotificationChannel(pkg, uid, channelId, ...)
     * 第二参是 uid 不是 userId, 传 userId 查到的是 uid=0 的渠道 (必然 null).
     * 目标 uid 来源: 应用自发 (opPkg 与 pkg 相同, 或旧签名无 opPkg) 时
     * callingUid 就是目标 uid; 推送代发时 callingUid 是推送服务的,
     * 改用 AppRecord 里的应用 uid; 都拿不到返回 -1.
     */
    static int chooseTargetUid(String pkg, String opPkg, int callingUid, int appRecordUid) {
        boolean selfPost = opPkg == null || opPkg.isEmpty() || opPkg.equals(pkg);
        if (selfPost && callingUid > 0)
            return callingUid;
        if (appRecordUid > 0)
            return appRecordUid;
        return -1;
    }

    // ---------------------------------------------------------------- 相关性

    /**
     * 是否值得记录: 参与自动冻结, 且 (最近被唤醒过 或 当前仍处于冻结/待解冻).
     * 不参与冻结的应用通知再多也不记, 避免刷屏.
     */
    static boolean isRelevant(boolean freezeEnabled, boolean hasRecentWake, boolean currentlyFrozen) {
        return freezeEnabled && (hasRecentWake || currentlyFrozen);
    }

    // ---------------------------------------------------------------- 横幅门推测

    /**
     * 按 AOSP 已知规则推测可能吞掉横幅的门, 多个用逗号并列; 没有明显命中返回
     * {@code none-obvious} (说明要往厂商 SystemUI / 勿扰 / 屏幕状态方向查).
     *
     * @param silentKnown        isSilent 是否成功读到
     * @param silent             notification.isSilent()
     * @param onlyAlertOnce      FLAG_ONLY_ALERT_ONCE
     * @param seenBefore         同 pkg|user|tag|id 在本进程生命周期内见过 (近似 isUpdate)
     * @param groupSummary       FLAG_GROUP_SUMMARY
     * @param suppressGrouping   suppressAlertingDueToGrouping() 结果
     * @param foregroundService  FLAG_FOREGROUND_SERVICE
     * @param channelImportance  渠道重要性, 未知传 {@link #IMPORTANCE_UNKNOWN}
     * @param whenAgeSec         now - notification.when 的秒数, when 未知传负数
     * @param priorCount60s      同包最近 60 秒内此前已记录的通知数
     */
    static String guessGates(boolean silentKnown, boolean silent,
                             boolean onlyAlertOnce, boolean seenBefore,
                             boolean groupSummary, boolean suppressGrouping,
                             boolean foregroundService,
                             int channelImportance, long whenAgeSec,
                             int priorCount60s) {
        List<String> gates = new ArrayList<>();
        if (silentKnown && silent)
            gates.add("silent-flag");
        if (onlyAlertOnce && seenBefore)
            gates.add("only-alert-once-update");
        if (groupSummary)
            gates.add("group-summary");
        if (suppressGrouping)
            gates.add("group-suppress");
        if (foregroundService)
            gates.add("foreground-service");
        if (channelImportance != IMPORTANCE_UNKNOWN && channelImportance < IMPORTANCE_HIGH)
            gates.add("channel-importance-low");
        if (whenAgeSec >= WHEN_STALE_SEC)
            gates.add("when-stale");
        if (priorCount60s >= BURST_PRIOR_COUNT)
            gates.add("burst-cooldown");
        if (gates.isEmpty())
            return "none-obvious";
        return String.join(",", gates);
    }

    /**
     * suppressAlertingDueToGrouping 的等价计算 (该方法是 @hide, 反射不到时用这个):
     * 分组提醒行为为 SUMMARY 时子通知被静默, 为 CHILDREN 时摘要被静默.
     */
    static boolean suppressAlertingDueToGrouping(String group, int groupAlertBehavior,
                                                 boolean groupSummary) {
        if (group == null)
            return false;
        if (groupAlertBehavior == GROUP_ALERT_SUMMARY)
            return !groupSummary;
        if (groupAlertBehavior == GROUP_ALERT_CHILDREN)
            return groupSummary;
        return false;
    }

    // ---------------------------------------------------------------- 见过/突发登记

    /**
     * 「见过」登记: key = pkg#userId|tag|id -> 首次见过时刻 (elapsedRealtime).
     * 近似系统侧 isUpdate: 同 key 再次入队大概率是更新. 有界: 超过 1 小时清理,
     * 条数超上限淘汰最旧.
     */
    static final class SeenRegistry {
        static final long RETENTION_MS = 60L * 60L * 1000L;
        static final int MAX_ENTRIES = 1024;

        private final Map<String, Long> firstSeenMs = new LinkedHashMap<>();
        /** 上次全表清理时刻; 入队是系统热路径, 清理限频到 60 秒一次. */
        private long lastCleanupMs = 0L;

        /**
         * 登记一次入队, 返回距首次见过的毫秒数; 首次见过返回 -1.
         */
        synchronized long markSeen(String key, long nowMs) {
            if (key == null || nowMs < 0L)
                return -1L;
            if (nowMs - lastCleanupMs >= 60_000L || firstSeenMs.size() >= MAX_ENTRIES) {
                cleanupExpiredLocked(nowMs);
                lastCleanupMs = nowMs;
            }
            Long first = firstSeenMs.get(key);
            if (first != null && nowMs - first > RETENTION_MS) {
                // 太久以前见过的不算更新近似, 按首次重新登记.
                firstSeenMs.remove(key);
                first = null;
            }
            if (first == null) {
                firstSeenMs.put(key, nowMs);
                while (firstSeenMs.size() > MAX_ENTRIES) {
                    Iterator<String> it = firstSeenMs.keySet().iterator();
                    if (!it.hasNext())
                        break;
                    it.next();
                    it.remove();
                }
                return -1L;
            }
            return nowMs - first;
        }

        private void cleanupExpiredLocked(long nowMs) {
            Iterator<Map.Entry<String, Long>> it = firstSeenMs.entrySet().iterator();
            while (it.hasNext()) {
                if (nowMs - it.next().getValue() > RETENTION_MS)
                    it.remove();
            }
        }

        synchronized int sizeForTests() {
            return firstSeenMs.size();
        }
    }

    /**
     * 同包突发计数: key = pkg#userId -> 最近入队时刻队列, 只保留 60 秒窗口.
     * 用来看补收消息一口气发一串、撞上 cooldown/限流的迹象. 有界同上.
     */
    static final class BurstRegistry {
        static final long WINDOW_MS = 60L * 1000L;
        static final int MAX_PACKAGES = 256;
        static final int MAX_PER_PACKAGE = 128;

        private final Map<String, Deque<Long>> recentMs = new LinkedHashMap<>();

        /**
         * 登记一次入队, 返回此前 60 秒内同包已记录的条数 (不含本次).
         */
        synchronized int markAndCountPrior(String key, long nowMs) {
            if (key == null || nowMs < 0L)
                return 0;
            Deque<Long> deque = recentMs.get(key);
            if (deque == null) {
                deque = new ArrayDeque<>();
                recentMs.put(key, deque);
                while (recentMs.size() > MAX_PACKAGES) {
                    Iterator<String> it = recentMs.keySet().iterator();
                    if (!it.hasNext())
                        break;
                    String eldest = it.next();
                    if (eldest.equals(key))
                        break;
                    it.remove();
                }
            }
            while (!deque.isEmpty() && nowMs - deque.peekFirst() > WINDOW_MS)
                deque.pollFirst();
            int prior = deque.size();
            deque.addLast(nowMs);
            while (deque.size() > MAX_PER_PACKAGE)
                deque.pollFirst();
            return prior;
        }

        synchronized int sizeForTests() {
            return recentMs.size();
        }
    }
}
