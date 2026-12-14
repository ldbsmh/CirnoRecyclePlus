package nep.timeline.cirno.configs.settings;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 单个应用的冻结选项 (在 App 里长按应用弹出的面板里设置).
 *
 * <p>这些字段会被 Gson 序列化到 {@code /data/misc/CirnoRecycle/ApplicationSettings.json}
 * 的 {@code appOptions} 字段里 (key 是 {@code packageName#userId}).
 * 新增字段必须给合理默认值, 否则旧配置文件反序列化后是 0 / null, 行为会变得很奇怪.
 *
 * <p>「冻结豁免」类开关 ({@link #keepAudio} / {@link #keepLocation} / {@link #keepRecording} /
 * {@link #keepVpn} / {@link #keepNetwork} / {@link #allowNetworkSpeedExemption}) 默认全部关闭:
 * 模块默认按最激进的方式冻结, 要豁免哪些情况由用户在应用面板的「冻结选项」里自己打开.
 * 内存回收 ({@link #allowReclaim}) 和推送解冻 ({@link #wakeOnPush}) 属于独立功能, 仍默认开启.
 *
 * <p>白名单应用: 整应用不参与自动冻结, 但如果 {@link #processMode} 是「只冻选中 / 排除选中」,
 * 子进程仍会按规则部分冻结 (主进程永远保留), 详见 FreezerService.
 */
public class AppOptions {
    /** 自动冻结时冻结应用的全部进程. */
    public static final int PROCESS_MODE_ALL = 0;
    /** 自动冻结时只冻结 {@link #selectedProcesses} 里的进程. */
    public static final int PROCESS_MODE_ONLY = 1;
    /** 自动冻结时冻结除 {@link #selectedProcesses} 以外的进程. */
    public static final int PROCESS_MODE_EXCEPT = 2;

    /** 是否参与自动冻结. false = 这个应用永远不冻结 (仍然可以被内存回收). */
    public boolean enabled = true;

    /**
     * 后台播放音频时是否跳过冻结.
     *
     * <p>默认关闭, 由用户自己选择: 打开后正在放歌 / 放视频的应用不会被冻结,
     * 关着时即使正在播放音频也会被冻结.
     */
    public boolean keepAudio = false;

    /**
     * 冻结时是否保留网络连接 (Android 15 及以下会调用 socketDestroy, 打开后跳过).
     *
     * <p>默认关闭, 由用户自己选择: 打开后冻结时不断开该应用的网络,
     * 代理 / 防火墙 / 长连接类应用建议打开; 关着时按系统行为断网.
     */
    public boolean keepNetwork = false;

    /** 冻结时是否保留闹钟 (默认移除, 打开后不移除, 推送类应用可以这样保活). */
    public boolean keepAlarms = false;

    /**
     * 正在使用定位时是否跳过冻结.
     *
     * <p>默认关闭, 由用户自己选择: 打开后导航 / 轨迹记录 / 运动类应用在使用定位时不会被冻结;
     * 关着时即使正在使用定位也会被冻结.
     *
     * <p>注意: 用户显式打开 {@link #allowFreezeGoogle} 的 Google 服务不受这里影响,
     * 保持原来「允许冻结 Google 服务时跳过这三项保护」的语义.
     */
    public boolean keepLocation = false;

    /**
     * 正在录音时是否跳过冻结.
     *
     * <p>默认关闭, 由用户自己选择: 打开后录音机 / 通话录音 / 语音备忘在录音时不会被冻结;
     * 关着时即使正在录音也会被冻结.
     */
    public boolean keepRecording = false;

    /**
     * 正在使用 VPN 时是否跳过冻结.
     *
     * <p>默认关闭, 由用户自己选择: 打开后正在提供 VPN 服务的应用不会被冻结;
     * 关着时 VPN 应用也会被冻结 (表现为代理 / 分流失效).
     */
    public boolean keepVpn = false;

    /**
     * 是否允许「网速过高时跳过冻结」.
     *
     * <p>默认关闭, 由用户自己选择: 打开后应用正在高速下载 / 上传时先不冻结,
     * 等网速降下来再冻. 阈值是全局的, 见 {@link GlobalSettings#networkSpeedThresholdKbps}
     * (该值小于等于 0 时本开关不生效).
     */
    public boolean allowNetworkSpeedExemption = false;

    /** 是否允许内存回收模块回收这个应用的 cgroup 内存. */
    public boolean allowReclaim = true;

    /**
     * 收到推送 (FCM / 厂商推送广播) 时是否临时解冻.
     *
     * <p>默认开启: 冻结中的应用收到推送广播时先解冻 15 秒处理消息 / 拉取正文, 之后重新冻结.
     * 关掉后广播仍会投递, 但不会额外解冻, 消息可能要等打开应用才处理.
     */
    public boolean wakeOnPush = true;

    /**
     * 是否允许 ReKernel-X 内核网络包唤醒 (实验性, 默认关闭).
     *
     * <p>开启后, 该应用被冻结时只要 ReKernel-X 内核模块报告「该 UID 收到入站网络包」,
     * 就会像收到推送广播一样解冻 15 秒 (5 秒节流). 需要同时打开 {@link #wakeOnPush}.
     *
     * <p>为什么默认关闭: 内核 Network 事件是**任何**入站包 (包括 0 字节的 TCP ACK / 心跳),
     * 不是真正的推送; 默认开会让所有被冻结应用几乎永远冻不住. 只给确实需要「没有 FCM /
     * 厂商推送、只能靠长连接收消息」的应用单独打开.
     *
     * <p>同时必须有 ReKernel-X 内核模块并连接成功; 没连上时此字段无效.
     */
    public boolean wakeOnKernelNet = false;

    /**
     * Google 服务专用: 是否允许冻结这个应用.
     *
     * <p>GMS / GSF / Play 商店等默认受保护, 防止冻结后 FCM 推送收不到; 不使用 FCM
     * (或使用其他推送通道) 的用户可以在应用面板里显式打开. 没有打开时,
     * {@code AppRecord.isProtected()} 仍然会把这些应用当成受保护应用.
     *
     * <p>默认 false, 旧配置文件里没有这个字段时反序列化也是 false, 保持 FCM 安全行为.
     */
    public boolean allowFreezeGoogle = false;

    /**
     * 是否允许冻结这个**系统应用** (高危).
     *
     * <p>默认 false: 系统应用即使在列表里可见, 也默认不参与自动冻结. 用户必须在应用面板里
     * 显式打开这个开关才会放行; SystemUI / 设置 / providers 等关键包由
     * {@link nep.timeline.cirno.utils.SystemAppGuard} 硬保护, 打开也不生效.
     */
    public boolean freezeSystemApp = false;

    /** 自动冻结时冻结哪些进程: 全部 / 只冻结选中 / 排除选中. */
    public int processMode = PROCESS_MODE_ALL;

    /** 进程规则里选中的进程名 (完整进程名, 例如 com.tencent.mm:push). */
    public Set<String> selectedProcesses = new LinkedHashSet<>();

    /** 取选中进程集合, 兼容 JSON 里被写成 null 的情况. */
    public Set<String> selected() {
        if (selectedProcesses == null)
            selectedProcesses = new LinkedHashSet<>();
        return selectedProcesses;
    }

    /**
     * 按进程规则判断某个进程该不该被自动冻结.
     *
     * @param processName 完整进程名, 例如 {@code com.tencent.mm:push}; 为 null 时按「全部冻结」处理
     */
    public boolean shouldFreezeProcess(String processName) {
        if (processMode == PROCESS_MODE_ONLY)
            // 「只冻选中」语义下, 进程名未知 = 不在选中列表里, 不冻结.
            return processName != null && selected().contains(processName);
        if (processMode == PROCESS_MODE_EXCEPT)
            return processName == null || !selected().contains(processName);
        return true;
    }

    /** 校正手动改 JSON 改出来的非法值. */
    public void sanitize() {
        if (processMode != PROCESS_MODE_ONLY && processMode != PROCESS_MODE_EXCEPT)
            processMode = PROCESS_MODE_ALL;
        selected();
    }
}
