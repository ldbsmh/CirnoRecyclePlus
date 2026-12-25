package nep.timeline.cirno.configs.checkers;

import nep.timeline.cirno.CommonConstants;
import nep.timeline.cirno.GlobalVars;
import nep.timeline.cirno.configs.settings.AppOptions;
import nep.timeline.cirno.configs.settings.ApplicationSettings;
import nep.timeline.cirno.entity.AppRecord;
import nep.timeline.cirno.utils.SystemAppGuard;

public class AppConfigs {
    /**
     * 默认选项 (只读共享实例).
     *
     * <p>system_server 侧只需要读, 所以没有配置的应用直接返回这个实例, 不往配置里塞数据;
     * App 侧要改选项时必须走 {@code AppOptionsStore.getOrCreate()}, 不能改这个实例.
     */
    private static final AppOptions DEFAULT_OPTIONS = new AppOptions();

    public static String key(String packageName, int userId) {
        return packageName + "#" + userId;
    }

    public static boolean isWhiteApp(String pkg, int userId) {
        // 配置是异步读取的: 界面可能在配置加载完成之前就渲染应用列表, 这里必须做空判断.
        ApplicationSettings settings = GlobalVars.applicationSettings;
        if (settings == null || settings.whiteApps == null || pkg == null)
            return false;

        // 支持两种写法: `包名#userId` (推荐, 精确到用户) 或裸 `包名` (对所有用户生效).
        // 和 extraProtectedApps / extraFreezeAllowedApps 的键格式保持一致.
        // 另外 `#!包名#userId` 是对裸包名的「单用户排除」(在面板里给某个用户关掉白名单时写入).
        if (settings.whiteApps.contains("#!" + pkg + "#" + userId))
            return false;
        return settings.whiteApps.contains(pkg + "#" + userId)
                || settings.whiteApps.contains(pkg);
    }

    /**
     * 读取应用选项 (只读, 绝不修改返回值).
     *
     * <p>没有单独配置时返回共享的默认选项: 参与冻结、播放音频时跳过冻结、
     * 允许内存回收、冻结全部进程.
     */
    public static AppOptions getOptions(String pkg, int userId) {
        ApplicationSettings settings = GlobalVars.applicationSettings;
        if (settings == null || settings.appOptions == null || pkg == null)
            return DEFAULT_OPTIONS;

        // 精确的 `包名#userId` 优先; 没有时再看裸 `包名` 的统一配置 (对所有用户生效).
        AppOptions options = settings.appOptions.get(key(pkg, userId));
        if (options == null)
            options = settings.appOptions.get(pkg);
        if (options == null)
            return DEFAULT_OPTIONS;

        options.sanitize();
        return options;
    }

    /** 应用是否允许自动冻结. */
    public static boolean isFreezeEnabled(String pkg, int userId) {
        return getOptions(pkg, userId).enabled;
    }

    /**
     * 系统应用是否被用户**在应用面板里**显式允许冻结 (不含「强制忽略保护规则」).
     *
     * <p>硬保护名单 ({@link SystemAppGuard}) 里的包在这里永远是 false; 要放开硬保护必须靠
     * {@link #isForceFreeze}, 见它的注释.
     */
    public static boolean isSystemFreezeOption(String pkg, int userId) {
        if (pkg == null || SystemAppGuard.isHardBlocked(pkg) || SystemAppGuard.isNeverFreezable(pkg))
            return false;
        return getOptions(pkg, userId).freezeSystemApp;
    }

    /** 允许冻结这个系统应用: 面板开关 **或** 手写的强制忽略规则. */
    public static boolean isSystemFreezeAllowed(String pkg, int userId) {
        return isForceFreeze(pkg, userId) || isSystemFreezeOption(pkg, userId);
    }

    /** 这个包是否命中「内置白名单」({@code CommonConstants.whiteApps}). */
    public static boolean isBuiltinWhitelisted(String pkg) {
        return pkg != null && CommonConstants.isWhitelistApps(pkg);
    }

    /**
     * 用户是否把这个应用设成了「强制保护」(永不冻结、不回收、不清理子进程).
     *
     * <p>key 支持两种写法: {@code 包名#userId} (推荐) 或只写 {@code 包名} (对所有用户生效).
     */
    public static boolean isExtraProtected(String pkg, int userId) {
        if (pkg == null)
            return false;
        ApplicationSettings settings = GlobalVars.applicationSettings;
        if (settings == null || settings.extraProtectedApps == null)
            return false;
        return settings.extraProtectedApps.contains(pkg + "#" + userId)
                || settings.extraProtectedApps.contains(pkg);
    }

    /**
     * 用户是否手写了「强制忽略保护规则，允许冻结」({@code extraFreezeAllowedApps[包名] = true}).
     *
     * <p>命中后 {@code AppRecord.isProtected()} 直接返回 false: 内置白名单 / 系统应用默认保护 /
     * Google 保护 / 代理 / 文件选择器 / 自动填充 / 输入法 / 硬保护名单都会被跳过.
     * 唯一的例外是 {@code android} (system_server 自身): 冻住它等于模块把自己的宿主杀掉,
     * 所以 {@link SystemAppGuard#isNeverFreezable(String)} 的包永远返回 false.
     *
     * <p>key 支持 {@code 包名#userId} (精确) 和 {@code 包名} (所有用户); 精确项优先,
     * 这样可以写一条全局 true 再用 {@code 包名#uid: false} 单独关掉某个用户.
     */
    public static boolean isForceFreeze(String pkg, int userId) {
        if (pkg == null || SystemAppGuard.isNeverFreezable(pkg))
            return false;
        ApplicationSettings settings = GlobalVars.applicationSettings;
        if (settings == null || settings.extraFreezeAllowedApps == null)
            return false;
        Boolean exact = settings.extraFreezeAllowedApps.get(pkg + "#" + userId);
        if (exact != null)
            return exact;
        return Boolean.TRUE.equals(settings.extraFreezeAllowedApps.get(pkg));
    }

    /**
     * Google 服务是否被用户显式允许冻结.
     *
     * <p>默认返回 false: GMS / GSF / Play 商店等仍然受保护, 不会破坏 FCM.
     * 只对 {@link CommonConstants#isGoogleFamily(String)} 里的包生效, 其他应用一律 false.
     */
    public static boolean isGoogleFreezeAllowed(String pkg, int userId) {
        if (pkg == null || !CommonConstants.isGoogleFamily(pkg))
            return false;
        return getOptions(pkg, userId).allowFreezeGoogle;
    }

    /** 应用是否允许被内存回收模块回收. */
    public static boolean isReclaimAllowed(AppRecord appRecord) {
        if (appRecord == null || appRecord.getPackageName() == null)
            return true;
        return getOptions(appRecord.getPackageName(), appRecord.getUserId()).allowReclaim;
    }

    /**
     * 按应用的进程规则判断某个进程该不该被冻结.
     *
     * <p>进程名可能为 null (理论上不会), 这种情况按「全部冻结」处理, 保持旧行为.
     */
    public static boolean shouldFreezeProcess(AppOptions options, String processName) {
        if (options == null)
            return true;
        return options.shouldFreezeProcess(processName);
    }
}
