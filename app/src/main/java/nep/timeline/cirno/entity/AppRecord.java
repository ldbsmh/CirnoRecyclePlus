package nep.timeline.cirno.entity;

import android.content.pm.ApplicationInfo;
import android.os.Process;
import android.os.SystemClock;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import lombok.Data;
import nep.timeline.cirno.CommonConstants;
import nep.timeline.cirno.configs.checkers.AppConfigs;
import nep.timeline.cirno.utils.AutofillData;
import nep.timeline.cirno.utils.CredentialData;
import nep.timeline.cirno.utils.FilePickerGuard;
import nep.timeline.cirno.utils.InputMethodData;
import nep.timeline.cirno.utils.NetworkProxyGuard;
import nep.timeline.cirno.utils.PKGUtils;
import nep.timeline.cirno.virtuals.ProcessRecord;

@Data
public class AppRecord {
    private final String packageName;
    private final int userId;
    private final int uid;
    private final ApplicationInfo applicationInfo;
    /**
     * AppState 会被 reset() 整个替换, 内存回收线程会读它, 因此引用本身也要 volatile,
     * 否则可能读到已被替换掉的旧实例.
     */
    private volatile AppState appState;
    /** 冻结状态会被 Freezer / Binder 线程写、被 Memory 线程读, 必须 volatile. */
    private volatile boolean frozen;
    /**
     * 是否已经向系统上报过「整个 uid 已冻结」(reportOneUidFrozenStateChanged / socketDestroy / 移闹钟).
     *
     * <p>只有全部存活进程都冻结时才会上报; 上报之后即使进程自然死亡导致又走进「已全部冻结」的
     * 早退分支, 也不能重复上报, 解冻时也要知道该不该上报 unfrozen.
     */
    private volatile boolean reportedFrozen;
    private final List<ProcessRecord> processRecords = new CopyOnWriteArrayList<>();

    /**
     * 上一次由「配置对齐」补发自动冻结调度的时间 (elapsedRealtime).
     *
     * <p>用于限流: 进程写 cgroup 失败 / 规则选中的进程还没启动时, 避免每 2 秒都重试一次.
     */
    private volatile long lastAutoFreezeKickMs;

    /** 最近一次「完整冻结」开始的时间 (elapsedRealtime); 0 表示当前没有完整冻结. */
    private volatile long frozenSinceMs;

    /** 上一次尝试回收子进程的时间 (elapsedRealtime). */
    private volatile long lastChildReapMs;

    /** 已经回收过几轮子进程; 达到上限后进入退避, 防止 START_STICKY 服务反复拉起. */
    private volatile int childReapCount;

    /** 退避截止时间; 在此之前不再对这个应用做子进程回收. */
    private volatile long childReapBlockedUntilMs;

    public AppRecord(ApplicationInfo applicationInfo) {
        this.packageName = applicationInfo.packageName;
        this.userId = PKGUtils.getUserId(applicationInfo.uid);
        this.uid = applicationInfo.uid;
        this.applicationInfo = applicationInfo;
        this.appState = new AppState(this);
    }

    /**
     * 受保护 (不允许冻结) 的应用.
     *
     * <p>判定顺序 (v2.0.3): 用户「强制忽略保护规则」({@link #isForceFreeze}) 最先判断 ——
     * 命中就直接放行(只有 {@code android} 例外); 否则依次: 用户「强制保护」→ 输入法 →
     * 自动填充 / 通行密钥会话 → Google 服务 → 文件选择器 → 网络代理 →
     * 系统应用 (需「允许冻结此系统应用」) → 内置白名单.
     *
     * <p>注意: {@link #isProtectedForReclaim()} 走的是「忽略强制放行」的版本, 保证「允许冻结」
     * 不会顺手把系统应用 / 白名单应用的内存也回收掉.
     */
    public boolean isProtected() {
        return isProtectedInternal(true);
    }

    /**
     * 回收侧 (内存回收 / 清理子进程) 的保护判断: 和 {@link #isProtected()} 相同, 但**忽略**
     * 「强制忽略保护规则」的放行 —— 用户只想放开冻结, 不想让系统界面 / 桌面的内存被回收.
     */
    public boolean isProtectedForReclaim() {
        return isProtectedInternal(false);
    }

    private boolean isProtectedInternal(boolean honorForceFreeze) {
        if (packageName == null)
            return true;

        // 用户自己加的「强制保护」优先级最高: 连「强制忽略保护规则」也不能覆盖它.
        if (AppConfigs.isExtraProtected(packageName, userId))
            return true;

        // 系统共享 uid (1000 / 1001 等, 与 SystemUI / 设置 / 电话 / 蓝牙共用) 默认保护.
        // 只有用户明确打开「强制忽略保护规则」才放行; 放行后 FreezerService 只冻结目标进程,
        // 不按整个 uid 断网 / 移闹钟 / 上报冻结, 避免影响共享该 uid 的其他系统组件.
        if (uid < Process.FIRST_APPLICATION_UID) {
            if (honorForceFreeze && AppConfigs.isForceFreeze(packageName, userId))
                return false;
            return true;
        }

        // 手写的「强制忽略保护规则」: 连硬保护名单一起放开 (用户明确要求, 风险自负).
        // 只有 SystemAppGuard.NEVER_FREEZABLE (android / system_server 自身) 不会走到这里.
        if (honorForceFreeze && AppConfigs.isForceFreeze(packageName, userId))
            return false;
        // 当前输入法必须永久保护: 输入法被冻时系统发不出 show 请求, 没有安全的唤醒路径.
        // 按包名判断, 这样开机兜底 (InputMethodData.refreshFromSettings) 建立的保护也能命中.
        if (InputMethodData.isCurrentInputMethodPackage(packageName))
            return true;
        // 自动填充 / 通行密钥服务只在会话期间保护: 会话是它们的真实生命周期, 会话结束后
        // 必须允许重新冻结, 否则密码管理器/密钥提供方会长期常驻.
        if (AutofillData.hasActiveSession(this))
            return true;
        if (CredentialData.hasActiveSession(this))
            return true;
        // Google 服务默认受保护 (防止冻结 GMS 后 FCM 推送收不到).
        // 用户在不使用 FCM 时可以在应用面板里显式打开「允许冻结 Google 服务」.
        if (CommonConstants.isGoogleFamily(packageName))
            return !AppConfigs.isGoogleFreezeAllowed(packageName, userId);

        // 文件选择器 / 文档提供器: 冻住后系统启动 Activity、查询 ContentProvider 会一直等,
        // 表现就是「刚点开文件管理器就卡住」.
        if (FilePickerGuard.isFilePicker(packageName))
            return true;

        // TProxy / 防火墙类应用: 规则还在, 但用户态进程被冻住后整机流量会断.
        if (NetworkProxyGuard.isNetworkProxy(packageName))
            return true;

        // 系统应用 (含只装在 /product 的 OEM 预装包) 默认受保护; 用户在应用面板里
        // 显式打开「允许冻结此系统应用」后才放行 (硬保护名单要靠强制忽略规则放开).
        if (PKGUtils.isSystemApp(applicationInfo)
                && !AppConfigs.isSystemFreezeOption(packageName, userId))
            return true;

        // 内置白名单 (SystemUI / 桌面 / 相册 / 天气 / Magisk / 米家…): 默认绝对保护;
        // 要放行只能靠手写的「强制忽略保护规则」(上面的 honorForceFreeze 分支).
        return CommonConstants.isWhitelistApps(packageName);
    }

    /**
     * 用户自己加的白名单应用 (`ApplicationSettings.whiteApps`).
     *
     * <p>语义: 绝对保护 —— 不自动冻结、不允许手动冻结、不参与内存回收、不清理子进程
     * (见 {@code FreezerService} 里的多处 {@code isWhiteListed()} 判断).
     */
    public boolean isWhiteListed() {
        return AppConfigs.isWhiteApp(packageName, userId);
    }

    /** 旧代码用的「完全不处理」判断, 保持原有语义 (系统应用 / 内置保护 / 用户白名单). */
    public boolean isSystem() {
        return isProtected() || isWhiteListed();
    }

    public String getPackageNameWithUser() {
        if (userId == 0)
            return packageName;
        return packageName + ":" + userId;
    }

    /** 标记「刚刚进入完整冻结」; 已冻结时不会刷新时间, 保证 frozenSinceMs 是首次冻结时间. */
    public void markFrozenNow() {
        if (frozenSinceMs <= 0L)
            frozenSinceMs = SystemClock.elapsedRealtime();
    }

    /** 解冻 / 不再完整冻结时清掉冻结起点. */
    public void clearFrozenSince() {
        frozenSinceMs = 0L;
    }

    /** 解冻后允许下一次冻结重新计算深度回收的冷却与次数. */
    public void resetChildReapState() {
        lastChildReapMs = 0L;
        childReapCount = 0;
        childReapBlockedUntilMs = 0L;
    }

    public void reset() {
        this.frozen = false;
        this.reportedFrozen = false;
        this.appState = new AppState(this);
        clearFrozenSince();
        resetChildReapState();
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == null)
            return false;
        if (obj == this)
            return true;
        if (obj instanceof AppRecord appRecord)
            return getUserId() == appRecord.getUserId() && getPackageName().equals(appRecord.getPackageName());
        return false;
    }

    @Override
    public int hashCode() {
        int userId = getUserId();
        String packageName = getPackageName();
        return ((Integer.hashCode(userId) + 59) * 59) + (packageName == null ? 43 : packageName.hashCode());
    }
}
