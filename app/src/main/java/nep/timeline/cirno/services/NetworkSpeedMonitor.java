package nep.timeline.cirno.services;

import android.net.TrafficStats;
import android.os.SystemClock;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import nep.timeline.cirno.entity.AppState;
import nep.timeline.cirno.log.Log;

/**
 * 按 uid 采样网络速率 (字节/秒), 供「网速过高时跳过冻结」使用.
 *
 * <p>为什么用 {@link TrafficStats}: Android 只给应用暴露「累计收发字节数」这一种按 uid 的
 * 流量统计, 没有现成的「当前速率」接口. 所以这里自己存上一次的累计值和时间戳, 用
 * {@code (本次累计 - 上次累计) / 时间差} 算出速率. 累计计数是内核按 uid 记的, 进程退出 /
 * 新进程启动都不会清零, 因此这类差值是稳定的.
 *
 * <p>采样频率: {@link #MIN_SAMPLE_INTERVAL_MS} 限制同一个 uid 每秒最多真正读一次, 更频繁的
 * 调用直接复用上一次结果. 调用方 (RuntimeStateService 的 2 秒 tick) 不需要自己限频,
 * 也不需要用 Handler 自旋.
 *
 * <p>降级: {@code TrafficStats.getUidRxBytes} 在没有 BPF / qtaguid 统计的内核上会返回
 * {@link TrafficStats#UNSUPPORTED} (-1), 部分 ROM 的实现甚至会抛异常. 这两种情况都只记
 * 一次日志然后把整个功能标记为不可用 —— system_server 里的模块绝不能因为「统计不到流量」
 * 崩掉或者每 2 秒刷一行日志.
 */
public final class NetworkSpeedMonitor {
    /**
     * 同一个 uid 两次真正采样之间的最小间隔 (毫秒).
     *
     * <p>TrafficStats 读一次要走内核统计 (旧内核是 /proc 文件, 新内核是 BPF map), 并不便宜;
     * 而且 1 秒以内的差值受采样抖动影响很大, 没有实际意义.
     */
    private static final long MIN_SAMPLE_INTERVAL_MS = 1000L;

    /**
     * 折算速率时使用的最大时间差 (毫秒).
     *
     * <p>线程被长时间卡住 / 设备休眠醒来时, 两次采样可能隔了几分钟: 这时候用真实间隔算出来的
     * 「平均速率」会小得几乎没有意义, 按 10 秒上限折算相当于「这段时间有过大量流量」,
     * 更适合用来判断「这个应用刚才是不是在传东西」.
     */
    private static final long MAX_SAMPLE_INTERVAL_MS = 10_000L;

    /** uid -> 上一次的采样结果. */
    private static final Map<Integer, Sample> SAMPLES = new ConcurrentHashMap<>();

    /**
     * 读取时返回 {@link TrafficStats#UNSUPPORTED} 的 uid.
     *
     * <p>有些 ROM 只允许读「自己」的 uid 统计, 或者个别 uid 的统计被清掉过: 这种情况只影响
     * 这一个 uid, 不能让整个功能停用 —— 否则一台设备上只要有一个特殊 uid, 全机的网速豁免
     * 都会静默失效. 所以按 uid 记黑名单, 跳过它们, 其它应用照常采样.
     */
    private static final java.util.Set<Integer> UNSUPPORTED_UIDS = ConcurrentHashMap.newKeySet();
    private static final java.util.Set<Integer> UNSUPPORTED_LOGGED_UIDS = ConcurrentHashMap.newKeySet();

    /** 「读累计值 + 算增量 + 更新基准」必须是一个整体, 否则并发调用会把增量算丢或算重. */
    private static final Object LOCK = new Object();

    /** TrafficStats 在当前设备上是否已被确认整体不可用; 一旦为 true 就不再尝试读. */
    private static boolean unsupported;
    /** 「整体不可用」是否已经记过日志 (只记一次, 避免刷屏). */
    private static boolean unsupportedLogged;
    /** 抛异常的 uid 数; 达到阈值才认为「整个设备读不了」, 见 {@link #MAX_UNSUPPORTED_UIDS}. */
    private static final java.util.Set<Integer> EXCEPTION_UIDS = ConcurrentHashMap.newKeySet();
    /** 抛异常的 uid 达到这个数量才整体停用: 单个 uid 的偶发异常不该关掉全设备功能. */
    private static final int MAX_UNSUPPORTED_UIDS = 3;
    /** 采样缓存超过这个数量时清理一次过期项. */
    private static final int SAMPLE_CACHE_MAX = 256;
    /** 采样缓存项的最长保留时间: 超过就认为该应用已经很久没有流量了. */
    private static final long SAMPLE_CACHE_TTL_MS = 60_000L;

    private NetworkSpeedMonitor() {
    }

    /**
     * 采样一个 uid 的网络速率.
     *
     * @param uid 应用 uid ({@code AppRecord.getUid()})
     * @return 字节/秒; 第一次采样 (没有基准) / 没有流量 / 流量统计不可用时返回 0
     */
    public static long sample(int uid) {
        if (uid < 0)
            return 0L;

        synchronized (LOCK) {
            if (unsupported)
                return 0L;
            // 这个 uid 的统计读不到: 跳过它, 但其它应用照常采样.
            if (UNSUPPORTED_UIDS.contains(uid))
                return 0L;

            long now = SystemClock.elapsedRealtime();
            Sample previous = SAMPLES.get(uid);

            // 限频: 距上次真正读到累计值不足 1 秒时直接复用上次算出的速率,
            // 这样「2 秒 tick」和「手动冻结按钮」同时调用也不会多读一次.
            if (previous != null && now - previous.sampledAtMs < MIN_SAMPLE_INTERVAL_MS)
                return previous.bps;

            long total = readTotalBytes(uid);
            if (total < 0L)
                return 0L;

            // 第一次采样只建立基准: 没有「上一个点」就无从谈速率.
            if (previous == null) {
                SAMPLES.put(uid, new Sample(now, total, 0L));
                return 0L;
            }

            long interval = now - previous.sampledAtMs;
            if (interval <= 0L) {
                // elapsedRealtime 理论上单调, 这里只是防御: 时间戳异常时不更新基准, 直接返回旧值.
                return previous.bps;
            }
            if (interval > MAX_SAMPLE_INTERVAL_MS)
                interval = MAX_SAMPLE_INTERVAL_MS;

            // 累计值反而变小 = uid 被复用 / 统计被清空, 不能当成「负流量」, 按 0 处理并重建基准.
            long delta = total - previous.totalBytes;
            long bps = delta > 0L ? delta * 1000L / interval : 0L;

            SAMPLES.put(uid, new Sample(now, total, bps));
            purgeStaleSamples(now);
            return bps;
        }
    }

    /**
     * 清掉过期 / 超量的采样缓存.
     *
     * <p>应用卸载后它的 uid 再也不会被采样, 缓存项会一直留着; 超过阈值时顺手清一次,
     * 避免 Map 随着安装列表变化慢慢变大.
     */
    private static void purgeStaleSamples(long now) {
        if (SAMPLES.size() <= SAMPLE_CACHE_MAX)
            return;
        SAMPLES.entrySet().removeIf(entry -> {
            Sample sample = entry.getValue();
            return sample == null || now - sample.sampledAtMs > SAMPLE_CACHE_TTL_MS;
        });
    }

    /**
     * 采样并写回 {@link AppState}.
     *
     * <p>所有需要「速率」的地方 (状态文件、冻结判断) 都通过它, 保证 AppState 里的值
     * 和采样结果一致, 不会出现两处各算一遍对不上的情况.
     *
     * @return 采样到的字节/秒 (同 {@link #sample(int)})
     */
    public static long sampleInto(AppState appState, int uid) {
        long bps = sample(uid);
        if (appState != null) {
            try {
                appState.setNetworkSpeedBps(bps);
            } catch (Throwable throwable) {
                // setter 本身不会抛异常; 这里只是为了「任何新增逻辑都不许把 system_server 带崩」的约定.
                Log.w("写入网络速率失败: " + throwable);
            }
        }
        return bps;
    }

    /**
     * 读取 uid 的累计收发字节数.
     *
     * @return 累计值; 返回 -1 表示当前设备上流量统计不可用 (已自动降级)
     */
    private static long readTotalBytes(int uid) {
        long rx;
        long tx;
        try {
            rx = TrafficStats.getUidRxBytes(uid);
            tx = TrafficStats.getUidTxBytes(uid);
        } catch (Throwable throwable) {
            // 抛异常通常是 binder 不通 / BPF map 读失败, 往往是系统性的; 但单次异常也可能是
            // 某个 uid 刚好被回收, 所以累计到阈值才整体停用.
            if (EXCEPTION_UIDS.add(uid)) {
                noteException("读取 uid " + uid + " 流量时抛异常: " + throwable);
                Log.w("uid " + uid + " 的流量采样暂时异常: " + throwable);
            }
            return -1L;
        }

        // UNSUPPORTED (-1): 内核没有这个 uid 的统计, 或者当前进程没有读取它的权限.
        // 只把这一个 uid 拉黑, 其它应用的统计很可能完全正常.
        if (rx == TrafficStats.UNSUPPORTED || tx == TrafficStats.UNSUPPORTED || rx < 0L || tx < 0L) {
            if (UNSUPPORTED_UIDS.add(uid) && UNSUPPORTED_LOGGED_UIDS.add(uid))
                Log.w("uid " + uid + " 的流量统计不可用, 跳过该应用的网速采样");
            SAMPLES.remove(uid);
            return -1L;
        }

        // uid 的瞬时异常可能恢复; 成功读到值后允许将来异常重新计入.
        EXCEPTION_UIDS.remove(uid);
        UNSUPPORTED_UIDS.remove(uid);

        // 单个 uid 的累计流量不会超过 long, 正常相加不会溢出.
        return rx + tx;
    }

    /** 记录一次「读统计抛异常」; 累计到 {@link #MAX_UNSUPPORTED_UIDS} 次才整体停用 (调用方已持有 {@link #LOCK}). */
    private static void noteException(String reason) {
        if (EXCEPTION_UIDS.size() < MAX_UNSUPPORTED_UIDS)
            return;
        disable("至少 " + MAX_UNSUPPORTED_UIDS + " 个 uid 均发生读取异常 (最新: " + reason + ")");
    }

    /** 停用整个功能并只记一次日志 (调用方已持有 {@link #LOCK}). */
    private static void disable(String reason) {
        unsupported = true;
        if (unsupportedLogged)
            return;
        unsupportedLogged = true;
        Log.w("网速采样不可用 (" + reason + "), 网速豁免功能已停用");
    }

    /** 一个 uid 的采样基准: 上次采样的时刻、累计字节数、以及算出来的速率. */
    private static final class Sample {
        private final long sampledAtMs;
        private final long totalBytes;
        private final long bps;

        private Sample(long sampledAtMs, long totalBytes, long bps) {
            this.sampledAtMs = sampledAtMs;
            this.totalBytes = totalBytes;
            this.bps = bps;
        }
    }
}
