package nep.timeline.cirno.services;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Binder 唤醒策略的轻量状态机。
 *
 * <p>只负责判断「本次 Binder 事件是否值得触发一次解冻/延长解冻窗口」，不执行 cgroup I/O。
 * 调用方应在 ReKernel 专用 Handler 线程串行调用，内部同步仍作为回退保护。
 */
final class BinderWakePolicy {
    /** 连续 Binder 事务的最小处理间隔；首次冻结唤醒不受此限制。 */
    static final long MIN_DISPATCH_INTERVAL_MS = 250L;

    private static final Map<Integer, Long> LAST_DISPATCH_MS = new HashMap<>();
    private static final Map<Integer, Long> ACTIVE_UNTIL_MS = new HashMap<>();

    private BinderWakePolicy() {
    }

    /** 同步事务全部处理；异步事务仅处理 free_buffer_full，避免普通 oneway 噪声唤醒。 */
    static boolean shouldHandleEvent(int oneway, int binderType, int freeBufferFullType) {
        return oneway != 1 || binderType == freeBufferFullType;
    }

    /** 旧 ReKernel 文本协议对应的事件分类。 */
    static boolean shouldHandleLegacyEvent(int oneway, String binderType) {
        return oneway != 1 || "free_buffer_full".equals(binderType);
    }

    /**
     * 判断 UID 是否处于需要 Binder 唤醒的状态。
     *
     * <p>冻结状态下立即放行；已被本策略唤醒的 3 秒窗口内，按 250ms 节流延长窗口；
     * 完全未冻结且不在窗口内的普通 Binder 流量直接忽略，不再反复进入 FreezerService。
     */
    static synchronized boolean shouldDispatch(int uid, long nowMs, boolean hasFrozenState,
                                                long wakeWindowMs) {
        if (uid <= 0 || nowMs < 0L || wakeWindowMs <= 0L)
            return false;

        Long activeUntil = ACTIVE_UNTIL_MS.get(uid);
        boolean inWakeWindow = activeUntil != null && nowMs <= activeUntil;
        if (!hasFrozenState && !inWakeWindow)
            return false;

        // 节流同样适用于 Java 标记仍显示冻结的阶段：第一次写入 cgroup.freeze=0
        // 是异步请求，内核完成切换前标记可能暂时仍为 frozen。不能让每一条 Binder
        // 事务都重复进入 FreezerService / 重复写 cgroup；间隔后仍可重试失败的解冻。
        Long lastDispatch = LAST_DISPATCH_MS.get(uid);
        if (lastDispatch != null && nowMs >= lastDispatch
                && nowMs - lastDispatch < MIN_DISPATCH_INTERVAL_MS)
            return false;

        LAST_DISPATCH_MS.put(uid, nowMs);
        ACTIVE_UNTIL_MS.put(uid, nowMs + wakeWindowMs);
        cleanupExpired(nowMs);
        return true;
    }

    private static void cleanupExpired(long nowMs) {
        if (ACTIVE_UNTIL_MS.size() <= 256)
            return;
        Iterator<Map.Entry<Integer, Long>> iterator = ACTIVE_UNTIL_MS.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Integer, Long> entry = iterator.next();
            if (entry.getValue() == null || entry.getValue() < nowMs) {
                LAST_DISPATCH_MS.remove(entry.getKey());
                iterator.remove();
            }
        }
    }

    /**
     * 将 ReKernel 事件中的运行 UID 映射到应用 UID。
     * targetPid > 0 时必须确认当前 PID 仍属于事件 UID；不匹配表示事件已过期或 PID 已复用。
     * targetPid <= 0 用于不提供 PID 的旧协议，保留原 UID 行为。
     */
    static int resolveApplicationUid(int eventUid, int targetPid,
                                     int currentRunningUid, int applicationUid) {
        if (eventUid <= 0)
            return -1;
        if (targetPid <= 0)
            return eventUid;
        if (applicationUid <= 0)
            return -1;
        // 不同 ReKernel-X / 内核实现可能上报运行 UID 或所属应用 UID；两者任一与当前
        // AMS ProcessRecord 一致即可确认 PID 仍属于同一应用，避免误拒绝 isolated 进程事件。
        if (currentRunningUid != eventUid && applicationUid != eventUid)
            return -1;
        return applicationUid;
    }

    /** 仅供单元测试隔离状态。 */
    static synchronized void resetForTests() {
        LAST_DISPATCH_MS.clear();
        ACTIVE_UNTIL_MS.clear();
    }
}
