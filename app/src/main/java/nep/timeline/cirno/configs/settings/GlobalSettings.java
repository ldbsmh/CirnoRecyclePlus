package nep.timeline.cirno.configs.settings;

import nep.timeline.cirno.memory.MemorySettings;

/**
 * 全局配置 (对应 {@code /data/misc/CirnoRecycle/GlobalSettings.json}).
 *
 * <p>新增字段时必须给合理默认值: 旧配置文件里缺字段时 Gson 会保留字段初始值, 所以默认值
 * 就是「老用户升级后的行为」.
 */
public class GlobalSettings {
    /** 默认的网速豁免阈值 (KB/s). 与 {@link AppOptions#allowNetworkSpeedExemption} 配合使用. */
    public static final int DEFAULT_NETWORK_SPEED_THRESHOLD_KBPS = 100;

    public int netlinkUnit;
    public MemorySettings memory = new MemorySettings();

    /**
     * 网速豁免的全局阈值 (KB/s).
     *
     * <p>这里没有「每个应用单独设一个阈值」的选项: 只有这一个全局值, 配合
     * {@link AppOptions#allowNetworkSpeedExemption} 决定「这个应用现在是不是在高速传输」.
     * 采样到的速率大于等于该值 (KB/s) 时跳过本次冻结.
     *
     * <p>{@code <= 0} 表示关闭网速豁免 (相当于对全部应用关掉这个功能).
     * 手改 JSON 写成负数时, 读取方会按 0 处理 (用 {@link #effectiveNetworkSpeedThresholdKbps()}),
     * 不会被当成「负数阈值」实现成永远豁免.
     */
    public int networkSpeedThresholdKbps = DEFAULT_NETWORK_SPEED_THRESHOLD_KBPS;

    /** 是否启用系统 binder freezer 的状态回调（用于让 PowerManagerService 识别冻结进程）。 */
    public boolean wakeLockManagementEnabled = true;

    /**
     * 气泡小窗存在期间不冻结该应用 (含气泡收起贴边状态).
     *
     * <p>默认关闭, 需要用户在设置里手动开启: 开启后气泡收起贴边也不冻结,
     * 点图标展开走 TaskView 恢复不用等解冻; 关闭 (默认) 时行为与旧版完全一致,
     * 气泡收起后按普通后台应用冻结. 旧配置文件没有这个字段时 Gson 反序列化
     * 保留字段初始值, 即默认关. 改完 2 秒内热重载到 system_server, 不用重启.
     */
    public boolean keepBubbleAppsUnfrozen = false;

    /**
     * 校正后的网速豁免阈值 (KB/s); {@code <= 0} 表示关闭网速豁免.
     *
     * <p>为什么在读取处 clamp 而不是在反序列化时改字段: 配置对象是 App 与 system_server
     * 共享的可写快照, 顺手改字段会掩盖用户的错误输入; 而读取方每 2 秒都会读一次,
     * 在读取处统一校正最省事, 也不会让「负数」这种非法值漏进冻结判断.
     */
    public int effectiveNetworkSpeedThresholdKbps() {
        if (networkSpeedThresholdKbps < 0)
            return 0;
        return networkSpeedThresholdKbps;
    }

    /**
     * 是否记录调试档日志 (Log.d, 写进 current.debug.log).
     *
     * <p>默认关闭: 调试日志量大, 平时不写. 打开后日志页切到「调试」就能看到调试输出,
     * 改完 2 秒内热重载到 system_server, 不用重启. 信息档 (current.log) 始终照常写.
     */
    public boolean debugLogEnabled = false;
}
