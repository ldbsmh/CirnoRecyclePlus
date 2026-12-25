package nep.timeline.cirno.utils;

import java.util.Set;

/**
 * 系统应用的「硬保护」名单.
 *
 * <p>允许用户冻结系统应用是高危功能: 冻结 SystemUI / Settings / telephony provider 这类进程会让
 * 整机不可用, 而且冻住之后没有任何安全路径能把它叫醒. 所以默认即使打开了「显示系统软件」并在
 * 应用面板里显式允许, 下面这些包也永远不允许冻结.
 *
 * <p><b>v2.0.3 起</b>: 用户可以在 {@code ApplicationSettings.json} 的
 * {@code extraFreezeAllowedApps} 里手写 {@code "包名": true} 来**强制忽略**这份名单
 * (见 {@code AppConfigs.isForceFreeze}) —— 只有 {@link #NEVER_FREEZABLE} 里的
 * {@code android} (system_server 自身) 例外: 冻住它等于模块把自己的宿主杀掉, 没有任何意义.
 *
 * <p>判断分两类:
 * <ul>
 *     <li>精确包名: 系统框架 / 桌面 / 设置 / 电话 / 权限控制器;</li>
 *     <li>按前缀: 所有 `com.android.providers.*` / `com.google.android.providers.*` ——
 *         ContentProvider 被冻住会让调用方一直等, 表现就是「打开文件选择器 / 相册卡死」.</li>
 * </ul>
 */
public final class SystemAppGuard {
    private static final Set<String> HARD_BLOCKED = Set.of(
            "android",
            "com.android.systemui",
            "com.android.settings",
            "com.android.phone",
            "com.android.shell",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.providers.settings",
            "com.android.providers.telephony",
            "com.android.providers.contacts",
            "com.android.providers.media",
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            // 各 OEM 桌面: 桌面进程被冻住时按 Home / 切换任务会直接黑屏, 没有安全的恢复路径.
            "com.miui.home",
            "com.mi.android.globallauncher",
            "com.oppo.launcher",
            "com.coloros.launcher",
            "com.bbk.launcher2",
            "com.huawei.android.launcher",
            "com.sec.android.app.launcher",
            "com.hihonor.android.launcher",
            "net.oneplus.launcher",
            // 核心系统服务: 冻住后可能直接导致通话 / 网络 / 蓝牙异常.
            "com.android.server.telecom",
            "com.android.networkstack",
            "com.android.networkstack.tethering",
            "com.android.bluetooth"
    );

    /**
     * 连「强制忽略保护规则」也放不开的包.
     *
     * <p>只有 {@code android} —— 它就是 system_server 自己 (模块注入的宿主), 冻结它等于
     * 当场把模块和整个系统服务进程冻死, 不是「用户自己负责」能解释的副作用, 所以留作硬底线.
     */
    private static final Set<String> NEVER_FREEZABLE = Set.of("android");

    private SystemAppGuard() {
    }

    /** 这个包是否属于「默认永远不允许冻结」的系统关键组件 (可被强制忽略规则覆盖). */
    public static boolean isHardBlocked(String packageName) {
        if (packageName == null || packageName.isEmpty())
            return true;
        if (HARD_BLOCKED.contains(packageName))
            return true;
        return packageName.startsWith("com.android.providers.")
                || packageName.startsWith("com.google.android.providers.");
    }

    /** 这个包是否连「强制忽略保护规则」也放不开 (目前只有 system_server 自身). */
    public static boolean isNeverFreezable(String packageName) {
        return packageName == null || NEVER_FREEZABLE.contains(packageName);
    }
}
