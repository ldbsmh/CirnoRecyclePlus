package nep.timeline.cirno.runtime;

import java.util.ArrayList;
import java.util.List;

/** 单个应用的运行时冻结状态 (由 system_server 生成). */
public class AppRuntimeState {
    public String packageName;
    public int userId;
    public int uid;

    /** Cirno 记录的整应用冻结标记 (至少有进程被冻结时为 true). */
    public boolean frozen;

    /** 存活进程数. */
    public int liveProcesses;

    /** 其中已冻结的进程数. */
    public int frozenProcesses;

    // 以下状态与 Cirno 的冻结判定一致, 界面可以据此解释「为什么这个应用还没被冻结」.
    public boolean visible;
    public boolean audio;
    public boolean location;
    public boolean recording;
    public boolean vpn;
    /** 正在显示悬浮窗 (应用侧可见 + AppOps 允许, 两个来源的交集). */
    public boolean overlay;
    /** 存在气泡小窗且「气泡不冻结」开关开启 (旧状态文件没有该字段时为 false). */
    public boolean bubble;

    /**
     * 应用 cgroup 的 {@code memory.current} (字节), 0 表示未知 (读不到 / 内核没开 memory 控制器).
     *
     * <p>由 {@code CgroupMemory.getCurrentBytes(uid)} 读取, 约 15 秒才刷新一次并量化到 1 MB:
     * 状态文件靠「内容签名」判断要不要重写, 每 2 秒都变的精确值会让磁盘写入量翻好几倍.
     */
    public long memoryBytes;

    /**
     * true 表示 {@link #memoryBytes} 是 cgroup 读不到时的近似值:
     * 应用各存活进程 /proc/&lt;pid&gt;/status 的 VmRSS 之和 (不含页缓存, 共享页可能重复计算).
     */
    public boolean memoryApprox;

    /** 最近一次采样到的网络速率 (字节/秒), 0 表示没有流量 / 采样不可用. */
    public long networkSpeedBps;

    /** 应用的所有存活进程. */
    public List<ProcessRuntimeState> processes = new ArrayList<>();
}
