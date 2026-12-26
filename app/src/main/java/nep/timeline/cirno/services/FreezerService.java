package nep.timeline.cirno.services;

import android.os.Build;
import android.os.Process;
import android.os.SystemClock;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import nep.timeline.cirno.CommonConstants;
import nep.timeline.cirno.GlobalVars;
import nep.timeline.cirno.configs.checkers.AppConfigs;
import nep.timeline.cirno.configs.settings.AppOptions;
import nep.timeline.cirno.configs.settings.GlobalSettings;
import nep.timeline.cirno.entity.AppRecord;
import nep.timeline.cirno.entity.AppState;
import nep.timeline.cirno.log.Log;
import nep.timeline.cirno.threads.FreezerHandler;
import nep.timeline.cirno.threads.Handlers;
import nep.timeline.cirno.utils.FilePickerGuard;
import nep.timeline.cirno.utils.ForceAppStandbyListener;
import nep.timeline.cirno.utils.FrozenRW;
import nep.timeline.cirno.utils.FreezerRetryState;
import nep.timeline.cirno.utils.NetworkProxyGuard;
import nep.timeline.cirno.virtuals.ProcessRecord;

public class FreezerService {
    /**
     * 冻结 / 解冻的串行锁.
     *
     * <p>自动冻结 (FreezerHandler 线程)、Binder / 广播唤醒触发的临时解冻 (各 Hook 线程)、
     * 手动冻结 (运行时状态线程) 可能同时操作同一个应用的 cgroup 状态; 不加锁会出现
     * 「进程级 frozen 标记」和「cgroup.freeze 实际值」对不上, 以及重复断网 / 移闹钟.
     */
    private static final Object LOCK = new Object();

    /** 配置对齐时补发自动冻结调度的最小间隔. */
    private static final long AUTO_FREEZE_KICK_INTERVAL_MS = 30_000L;

    /**
     * 因为网速过高而跳过冻结时, 隔多久再试一次.
     *
     * <p>必须重新排队而不是直接放弃: 网速降下来以后不会再有「应用退到后台」这类事件,
     * 直接 return 会让应用一直留在后台不被冻结. 30 秒一次既不会太频繁,
     * 也能在大文件下载结束后较快回到正常冻结节奏.
     */
    private static final long NETWORK_SPEED_RETRY_DELAY_MS = 30_000L;

    /**
     * 推送唤醒后的「免冻结窗口」: packageName -> 截止时间 (elapsedRealtime).
     *
     * <p>FCM / 厂商推送广播到达时目标应用可能还没创建进程，此时拿不到 AppRecord 来安排
     * 重新冻结；用包名记一个窗口，让 ProcessAddHook 3 秒后触发的冻结在窗口内直接跳过，
     * 窗口结束后再冻结。否则「推送刚拉起进程，3 秒后就被冻住」会表现为收不到推送.
     */
    private static final Map<String, Long> FREEZE_HOLD_UNTIL_MS = new ConcurrentHashMap<>();

    /**
     * 推送窗口的 key: `包名#userId` 精确到用户; 裸 `包名` 是兼容旧调用 / 拿不到用户时的兜底.
     *
     * <p>为什么必须带 userId: 主应用和分身/工作资料是同一个包名的两个独立 AppRecord
     * (UID 不同, 如 10338 / 1110338), 只按包名记窗口会让给分身续期的推送把主应用也挡住不冻结,
     * 反之亦然.
     */
    private static String holdKey(String packageName, int userId) {
        return packageName + "#" + userId;
    }

    /**
     * 冻结一个应用 (自动冻结入口, 由 FreezerHandler 在应用退到后台一段时间后调用).
     *
     * <p>与上游 Cirno 的区别:
     * <ul>
     *     <li>应用级选项: 可以整个应用「不冻结」, 可以「后台播放音频 / 定位 / 录音 / VPN 时不冻结」;</li>
     *     <li>网速豁免: 应用正在高速下载 / 上传时先跳过, 隔一段时间重试 (阈值是全局的);</li>
     *     <li>进程级规则: 可以只冻结部分进程 (例如只冻结推送进程, 保留主进程不冻);</li>
     *     <li>冻结时可以选择保留网络连接 / 闹钟.</li>
     * </ul>
     *
     * <p>只有全部存活进程都冻结成功时, 才把应用标记为 frozen 并通知系统
     * (reportOneUidFrozenStateChanged / socketDestroy); 只冻结了部分进程时只记录
     * 进程级冻结标记, 避免系统以为整个 uid 被冻结后做出错误调度.
     */
    public static void freezer(AppRecord appRecord) {
        synchronized (LOCK) {
            freezerLocked(appRecord);
        }
    }

    private static void freezerLocked(AppRecord appRecord) {
        if (appRecord == null || appRecord.isProtected())
            return;

        // v1.2.3: 白名单是绝对保护, 主进程和所有子进程都不允许自动冻结.
        // 以前只有「白名单 + 全部进程」才整应用跳过; 使用「排除选中」时子进程仍会被冻,
        // 悬浮窗跑在子进程里时就会表现为「正常几秒后悬浮窗不动」.
        if (appRecord.isWhiteListed())
            return;

        // 推送窗口内不冻结: 重新安排一次「窗口结束后的冻结」.
        long holdRemaining = freezeHoldRemaining(appRecord.getPackageName(), appRecord.getUserId());
        if (holdRemaining > 0) {
            FreezerHandler.sendFreezeMessageIgnoreMessages(appRecord, holdRemaining + 200);
            return;
        }

        AppState appState = appRecord.getAppState();
        if (appState == null)
            return;

        AppOptions options = AppConfigs.getOptions(appRecord.getPackageName(), appRecord.getUserId());
        // 应用级总开关: 长按面板里关掉「参与自动冻结」后, 这个应用永远不冻结.
        if (!options.enabled)
            return;

        // 用户显式允许冻结 Google 服务时, 跳过定位 / 录音 / VPN 保护; 但不跳过可见性判断.
        boolean forceGoogle = options.allowFreezeGoogle
                && CommonConstants.isGoogleFamily(appRecord.getPackageName());

        if (appState.isVisible())
            return;
        // 悬浮窗可见时必须保留运行: 应用可能没有前台 Activity, 但用户正看着它的悬浮窗.
        // 两个可见性来源 (WindowState.setViewVisibility + AppOps) 的交集在 OverlayHandler 里维护.
        if (appState.isOverlay())
            return;
        // 定位 / 录音 / VPN 三项保护以前是写死的, 现在按应用选项分别控制:
        // 默认全部关闭 (2.0.0 起), 要豁免就得在应用面板的「冻结选项」里自己打开.
        // 用户显式允许冻结 Google 服务时仍然跳过这三项 (保持原有 forceGoogle 语义).
        if (!forceGoogle && appState.isLocation() && options.keepLocation)
            return;
        if (!forceGoogle && appState.isRecording() && options.keepRecording)
            return;
        if (!forceGoogle && appState.isVpn() && options.keepVpn)
            return;
        // 正在后台播放音频: 默认不豁免 (打开该应用的「后台播放音频时不冻结」后才跳过).
        if (appState.isAudio() && options.keepAudio)
            return;

        // 先统计存活 / 已冻结进程. 注意不能像上游那样直接 `if (appRecord.isFrozen()) return`:
        // 应用整体冻结后如果又启动了新进程, 新进程需要按规则补冻, 否则会一直漏在外面.
        int liveProcesses = 0;
        int frozenProcesses = 0;
        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord == null || processRecord.isDeathProcess())
                continue;
            liveProcesses++;
            // Java `frozen` tracks accepted intent for immediate control flow. UID-level state
            // must use the last kernel-confirmed state, otherwise an accepted-but-not-yet-applied
            // FREEZE/THAW can prematurely notify or unnotify ActivityManager.
            if (processRecord.isKernelFrozenConfirmed())
                frozenProcesses++;
        }

        // 连一个存活进程都没有: 不标记冻结, 等应用真的启动进程后 ProcessAddHook 会再次触发.
        if (liveProcesses == 0) {
            appRecord.setFrozen(false);
            appRecord.clearFrozenSince();
            return;
        }
        // 已经全部冻结: 不重复冻结, 但「通知系统」这一步可能还没做过 (例如最后一个未冻结进程
        // 自然退出 / 手动只冻结了最后一个进程), 这里补一次, 保证系统状态和实际一致.
        if (frozenProcesses >= liveProcesses) {
            appRecord.setFrozen(true);
            appRecord.markFrozenNow();
            notifyFrozenLocked(appRecord);
            return;
        }

        // 网速豁免: 正在高速下载 / 上传时先不冻.
        //
        // 位置很关键: 必须放在「有存活进程且还没全冻」之后. 如果提前到最前面, 进程记录残留
        // (live == 0) 的应用会被无限「30 秒后再试」, 既永远不冻, 又每 30 秒刷一行日志,
        // 而且永远走不到上面的清理分支.
        //
        // 另外这里必须「重新排队」而不是直接 return: 网速降下来之后不会再有任何事件触发冻结,
        // 应用会一直留在后台不被冻.
        if (isNetworkSpeedExempt(options, appState)) {
            Log.d(appRecord.getPackageNameWithUser() + " 网速 " + (appState.getNetworkSpeedBps() / 1024L)
                    + " KB/s 达到阈值 " + getNetworkSpeedThresholdKbps() + " KB/s, 延后 "
                    + (NETWORK_SPEED_RETRY_DELAY_MS / 1000L) + " 秒再冻结");
            FreezerHandler.sendFreezeMessageIgnoreMessages(appRecord, NETWORK_SPEED_RETRY_DELAY_MS);
            return;
        }

        boolean anyFrozen = frozenProcesses > 0;
        boolean allFrozen = true;
        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord != null && !processRecord.isDeathProcess()
                    && processRecord.needsKernelThaw())
                allFrozen = false;
        }

        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord == null || processRecord.isDeathProcess())
                continue;
            if (processRecord.needsKernelThaw()) {
                allFrozen = false;
                Log.d("跳过自动冻结：等待内核解冻确认 " + processRecord.getProcessName()
                        + " pid=" + processRecord.getPid()
                        + " seq=" + processRecord.getFreezerOperationSequence());
                continue;
            }
            if (processRecord.isFrozen())
                continue;

            if (!shouldFreezeProcessLocked(appRecord, options, processRecord.getProcessName())) {
                allFrozen = false;
                continue;
            }

            FrozenRW.OperationResult freezeResult = FrozenRW.freeze(processRecord);
            if (freezeResult == FrozenRW.OperationResult.WRITE_ACCEPTED) {
                processRecord.setFrozen(true);
                processRecord.setManuallyFrozen(false);
                anyFrozen = true;
            } else {
                Log.w("自动冻结失败: " + processRecord.getProcessName()
                        + " pid=" + processRecord.getPid() + " result=" + freezeResult);
                allFrozen = false;
            }
        }

        // 一个进程都没冻上: 什么都不做, 避免把应用误标成「已冻结」.
        if (!anyFrozen)
            return;

        if (!allFrozen) {
            // 部分冻结 (进程规则排除了部分进程, 或某些进程写 cgroup.freeze 失败):
            // 不通知系统整个 uid 冻结, 也不动闹钟 / 网络, 只记录进程级冻结标记.
            Log.d(appRecord.getPackageNameWithUser() + " 已按进程规则部分冻结");
            syncReportedStateLocked(appRecord);
            return;
        }

        appRecord.setFrozen(true);
        appRecord.markFrozenNow();
        notifyFrozenLocked(appRecord);
    }

    /**
     * 判断某个进程是否允许被冻结 (自动 / 手动共用).
     *
     * <p>用户白名单应用只允许冻结子进程: 主进程一旦被冻住, 白名单应用会跳过 Binder
     * 临时解冻逻辑, 应用会直接无响应, 所以主进程永远排除在冻结之外.
     */
    public static boolean shouldFreezeProcess(AppRecord appRecord, AppOptions options, String processName) {
        // v1.2.3: 白名单是绝对保护, 任何进程都不允许冻.
        if (appRecord != null && appRecord.isWhiteListed())
            return false;
        return AppConfigs.shouldFreezeProcess(options, processName);
    }

    private static boolean shouldFreezeProcessLocked(AppRecord appRecord, AppOptions options, String processName) {
        return shouldFreezeProcess(appRecord, options, processName);
    }

    /** 进程名是否等于应用的主进程名 (Android 主进程名就是包名). */
    public static boolean isMainProcess(AppRecord appRecord, String processName) {
        return appRecord != null && (processName == null || processName.equals(appRecord.getPackageName()));
    }

    /**
     * 重新计算「整应用冻结标记 + 系统上报状态」.
     *
     * <p>进程级手动冻结 / 解冻、进程规则变化之后都要调用: 既可能从「部分冻结」变成「全部冻结」
     * (需要补上报), 也可能从「全部冻结」变成「部分冻结」(需要补上报 unfrozen), 否则系统侧状态会一直错下去.
     */
    public static void updateReportedState(AppRecord appRecord) {
        synchronized (LOCK) {
            syncReportedStateLocked(appRecord);
        }
    }

    private static void syncReportedStateLocked(AppRecord appRecord) {
        if (appRecord == null)
            return;
        updateFrozenFlagLocked(appRecord);
        if (appRecord.isFrozen())
            notifyFrozenLocked(appRecord);
        else if (appRecord.isReportedFrozen())
            reportUnfrozenLocked(appRecord);
    }

    /** 上报「uid 已解冻」(只有之前真的上报过 frozen 才需要). */
    private static void reportUnfrozenLocked(AppRecord appRecord) {
        if (appRecord == null || !appRecord.isReportedFrozen())
            return;
        if (appRecord.getUid() < 10000) {
            appRecord.setReportedFrozen(false);
            return;
        }
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.VANILLA_ICE_CREAM)
            Handlers.network.post(() -> CachedAppOptimizer.reportOneUidFrozenStateChanged(appRecord.getUid(), false));
        appRecord.setReportedFrozen(false);
    }

    /**
     * 第一次「全部进程都冻结」时通知系统: 移除闹钟、断网 / 上报 uid 冻结.
     *
     * <p>用 {@link AppRecord#isReportedFrozen()} 去重: 重复上报会让系统按错误的时机做调度,
     * 也会让日志被重复的 socketDestroy / removeAlarms 刷屏.
     */
    private static void notifyFrozenLocked(AppRecord appRecord) {
        if (appRecord == null || appRecord.isReportedFrozen())
            return;
        // Shared system UID: do not destroy UID-wide state; individual members can still freeze.
        if (appRecord.getUid() < 10000)
            return;

        // 系统共享 uid (1000 / 1001 等) 的冻结上报 / 断网 / 移闹钟会影响共享该 uid 的
        // SystemUI 等进程, 一律跳过. 即使用户强制放开, 也只冻结目标进程本身.
        if (appRecord.getUid() < Process.FIRST_APPLICATION_UID)
            return;

        // 白名单应用只做进程级部分冻结, 不上报「整个 uid 冻结」, 也不断网 / 移闹钟:
        // 它整体仍被用户视为「不冻结」, 上报会让系统按整个应用冻结去调度.
        // 注意不要把 reportedFrozen 清成 false: 如果它之前 (白名单之前) 真的上报过,
        // 这里清掉标记会导致以后解冻时不再上报 unfrozen, 系统侧状态会一直错着.
        if (appRecord.isWhiteListed())
            return;

        AppOptions options = AppConfigs.getOptions(appRecord.getPackageName(), appRecord.getUserId());
        if (!options.keepAlarms)
            Handlers.alarms.post(() -> ForceAppStandbyListener.removeAlarmsForUid(appRecord));

        if (!options.keepNetwork) {
            // 文件选择器 / 网络代理被冻住后断网会直接影响整机可用性; 这些包现在也会被
            // isProtected 提前挡住, 这里再兜一层, 防止旧冻结状态走到 socketDestroy.
            if (FilePickerGuard.isFilePicker(appRecord.getPackageName())
                    || NetworkProxyGuard.isNetworkProxy(appRecord.getPackageName())) {
                Log.d(appRecord.getPackageNameWithUser() + " 文件选择器 / 网络代理保护, 跳过断网");
            } else {
                Handlers.network.post(() -> {
                    // 冻结后毫秒级被解冻的场景: 不能把已经恢复运行的应用的连接断掉 / 上报成冻结.
                    if (!appRecord.isFrozen())
                        return;
                    if (Build.VERSION.SDK_INT > Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                        CachedAppOptimizer.reportOneUidFrozenStateChanged(appRecord.getUid(), true);
                        return;
                    }
                    NetworkManagementService.socketDestroy(appRecord);
                });
            }
        } else {
            // keepNetwork 打开时:
            // - Android 15 及以下: 跳过 socketDestroy;
            // - Android 16+: 不上报 uid frozen, 否则系统的冻结网络策略仍会切断网络,
            //   「保留网络连接」就形同虚设.
            Log.d(appRecord.getPackageNameWithUser() + " 保留网络连接");
        }

        // 仍然记为「已通知系统」, 只用于去重: 避免每 2 秒的配置对齐重复移闹钟 / 重复上报.
        appRecord.setReportedFrozen(true);
    }

    /**
     * 重新计算应用的整应用冻结标记: 只有「存在存活进程且全部冻结」才算冻结.
     *
     * <p>进程级手动冻结 / 解冻后也要调用它, 避免应用状态和进程状态对不上.
     */
    public static void updateFrozenFlag(AppRecord appRecord) {
        synchronized (LOCK) {
            updateFrozenFlagLocked(appRecord);
        }
    }

    private static void updateFrozenFlagLocked(AppRecord appRecord) {
        if (appRecord == null)
            return;

        int liveProcesses = 0;
        int frozenProcesses = 0;
        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord == null || processRecord.isDeathProcess())
                continue;
            liveProcesses++;
            // Java `frozen` tracks accepted intent for immediate control flow. UID-level state
            // must use the last kernel-confirmed state, otherwise an accepted-but-not-yet-applied
            // FREEZE/THAW can prematurely notify or unnotify ActivityManager.
            if (processRecord.isKernelFrozenConfirmed())
                frozenProcesses++;
        }

        boolean frozen = liveProcesses > 0 && frozenProcesses >= liveProcesses;
        appRecord.setFrozen(frozen);
        if (frozen)
            appRecord.markFrozenNow();
        else
            appRecord.clearFrozenSince();
    }

    /**
     * 解冻一个应用 (会解冻它所有被冻结的进程).
     *
     * @return 是否真的有进程被解冻 / 应用原来是冻结状态
     */
    public static boolean thaw(AppRecord appRecord) {
        synchronized (LOCK) {
            return thawLocked(appRecord);
        }
    }

    private static boolean thawLocked(AppRecord appRecord) {
        if (appRecord == null)
            return false;

        FreezerHandler.removeAppMessage(appRecord);

        boolean wasFrozen = appRecord.isFrozen();
        boolean reported = appRecord.isReportedFrozen();
        boolean anyThawed = false;

        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord == null || processRecord.isDeathProcess()
                    || (!processRecord.isFrozen() && !processRecord.needsKernelThaw()))
                continue;

            if (FrozenRW.thaw(processRecord) == FrozenRW.OperationResult.WRITE_ACCEPTED) {
                processRecord.setFrozen(false);
                processRecord.setManuallyFrozen(false);
                anyThawed = true;
            } else {
                Log.w(appRecord.getPackageNameWithUser() + " 解冻写入失败, 保留冻结状态: pid=" + processRecord.getPid());
            }
        }

        // 重新根据仍存活的进程标记计算 UID 状态。若全部进程仍冻结，不能错误上报解冻。
        updateFrozenFlagLocked(appRecord);
        if (appRecord.isFrozen()) {
            if (reported)
                notifyFrozenLocked(appRecord);
            return false;
        }
        if (!wasFrozen && !anyThawed && !reported)
            return false;

        reportUnfrozenLocked(appRecord);
        appRecord.clearFrozenSince();
        appRecord.resetChildReapState();
        return anyThawed || wasFrozen || reported;
    }

    /** 手动冻结单个进程 (调用方负责更新整应用冻结标记). */
    public static boolean freezeProcess(ProcessRecord processRecord) {
        synchronized (LOCK) {
            if (processRecord == null || processRecord.isDeathProcess()
                    || processRecord.isFrozen() || processRecord.needsKernelThaw())
                return false;
            FrozenRW.OperationResult result = FrozenRW.freeze(processRecord);
            if (result != FrozenRW.OperationResult.WRITE_ACCEPTED) {
                Log.w("手动冻结失败: " + processRecord.getProcessName()
                        + " pid=" + processRecord.getPid() + " result=" + result);
                return false;
            }
            processRecord.setFrozen(true);
            processRecord.setManuallyFrozen(true);
            return true;
        }
    }

    /** 手动解冻单个进程 (调用方负责更新整应用冻结标记). */
    public static boolean thawProcess(ProcessRecord processRecord) {
        synchronized (LOCK) {
            if (processRecord == null || processRecord.isDeathProcess()
                    || (!processRecord.isFrozen() && !processRecord.needsKernelThaw()))
                return false;
            if (FrozenRW.thaw(processRecord) != FrozenRW.OperationResult.WRITE_ACCEPTED)
                return false;
            processRecord.setFrozen(false);
            processRecord.setManuallyFrozen(false);
            return true;
        }
    }

    /**
     * 配置变化后的对齐 (每 2 秒由 RuntimeStateService 调用一次):
     *
     * <ul>
     *     <li>应用被设为「不冻结」/ 加入白名单 / 变成系统应用: 解冻它已经冻结的进程,
     *         否则这些进程会一直冻着 (Binder 唤醒也被拦截), 表现为应用打不开 / 推送收不到;</li>
     *     <li>进程规则从「全部」改成「只冻选中 / 排除选中」: 把不再符合规则的已冻结进程解冻;</li>
     *     <li>反过来的情况 (规则变宽 / 进程自然退出导致已经全冻结) 补一次系统通知.</li>
     * </ul>
     */
    public static void reconcile(AppRecord appRecord) {
        synchronized (LOCK) {
            reconcileLocked(appRecord);
        }
    }

    private static void reconcileLocked(AppRecord appRecord) {
        if (appRecord == null || appRecord.getPackageName() == null)
            return;

        // 上一次 THAW 已写入但内核尚未确认，或确认窗口耗尽仍读到 frozen：
        // 不能因 Java frozen 标记已提前清除而误认为进程完全解冻，更不能反向提交 FREEZE。
        if (hasPendingKernelThawProcess(appRecord)) {
            retryPendingKernelThawsLocked(appRecord);
            return;
        }

        // 系统应用 / 输入法 / 内置保护应用: 任何情况下都不允许保留冻结进程.
        if (appRecord.isProtected()) {
            if (hasFrozenProcess(appRecord) || appRecord.isFrozen() || appRecord.isReportedFrozen()) {
                Log.i(appRecord.getPackageNameWithUser() + " 是系统应用 / 内置保护应用, 解冻已冻结进程");
                thawLocked(appRecord);
            }
            return;
        }

        // v1.2.3: 白名单是绝对保护, 自动冻结的手动冻结的子进程也统一解冻.
        if (appRecord.isWhiteListed()) {
            if (hasFrozenProcess(appRecord) || appRecord.isFrozen() || appRecord.isReportedFrozen()) {
                Log.i(appRecord.getPackageNameWithUser() + " 是白名单, 解冻全部进程");
                thawLocked(appRecord);
            }
            return;
        }

        boolean enabled = AppConfigs.isFreezeEnabled(appRecord.getPackageName(), appRecord.getUserId());
        if (!enabled) {
            if (hasFrozenProcess(appRecord) || appRecord.isFrozen() || appRecord.isReportedFrozen()) {
                Log.i(appRecord.getPackageNameWithUser() + " 已设置为不冻结, 解冻已冻结进程");
                thawLocked(appRecord);
            }
            return;
        }

        AppOptions options = AppConfigs.getOptions(appRecord.getPackageName(), appRecord.getUserId());

        // 兜底: 应用已经可见 (Activity RESUMED / 窗口可见) 但还有冻结进程.
        //
        // 正常路径应该在「恢复任务」时就把进程解冻 (见 ActivityResumeThawHook). 如果那条
        // hook 因为 ROM 差异没装上 / 没命中, 用户切回来的画面就会一直卡在最后一帧. 这里每
        // 2 秒的对齐里补一次, 保证最坏情况 2 秒内恢复, 不会永久卡死.
        AppState visibleState = appRecord.getAppState();
        if (visibleState != null && visibleState.isVisible()
                && (hasFrozenProcess(appRecord) || appRecord.isFrozen() || appRecord.isReportedFrozen())) {
            Log.i(appRecord.getPackageNameWithUser() + " 已可见但仍有冻结进程, 解冻");
            thawLocked(appRecord);
            return;
        }

        if (!hasFrozenProcess(appRecord)) {
            if (appRecord.isFrozen() || appRecord.isReportedFrozen()) {
                updateFrozenFlagLocked(appRecord);
                if (appRecord.isReportedFrozen())
                    reportUnfrozenLocked(appRecord);
            }

            // 配置从「不冻结 / 白名单 / 规则排除」改成允许冻结时, 应用可能已经在后台了,
            // 不会再触发一次「进入后台」事件. 这里补一次冻结调度, 让设置即时生效
            // (30 秒内最多补一次, 避免写 cgroup 失败时每 2 秒重试).
            if (canAutoFreezeNow(appRecord, options)) {
                long now = SystemClock.elapsedRealtime();
                if (now - appRecord.getLastAutoFreezeKickMs() > AUTO_FREEZE_KICK_INTERVAL_MS) {
                    appRecord.setLastAutoFreezeKickMs(now);
                    FreezerHandler.sendFreezeMessage(appRecord, 2000);
                }
            }
            return;
        }

        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord == null || processRecord.isDeathProcess() || !processRecord.isFrozen())
                continue;
            if (shouldFreezeProcessLocked(appRecord, options, processRecord.getProcessName()))
                continue;

            if (FrozenRW.thaw(processRecord) == FrozenRW.OperationResult.WRITE_ACCEPTED) {
                processRecord.setFrozen(false);
                processRecord.setManuallyFrozen(false);
                Log.i(appRecord.getPackageNameWithUser() + " 进程规则已排除 " + processRecord.getProcessName() + ", 解冻");
            } else {
                Log.w(appRecord.getPackageNameWithUser() + " 进程规则已排除，但解冻写入失败: " + processRecord.getProcessName());
            }
        }

        // 重新对齐「整应用冻结标记 + 系统上报状态」: 处理进程死亡 / 手动操作导致的
        // 「全冻结但没上报」和「不再全冻结但已上报」两种情况.
        syncReportedStateLocked(appRecord);
    }

    /** 是否有存活且已冻结的进程. */
    public static boolean hasFrozenProcess(AppRecord appRecord) {
        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord != null && !processRecord.isDeathProcess() && processRecord.isFrozen())
                return true;
        }
        return false;
    }

    /** 是否有已冻结进程，或存在尚未得到内核 THAWED 确认的进程。 */
    public static boolean hasFrozenOrPendingThawProcess(AppRecord appRecord) {
        if (appRecord == null)
            return false;
        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord == null || processRecord.isDeathProcess())
                continue;
            if (processRecord.isFrozen() || processRecord.needsKernelThaw())
                return true;
        }
        return false;
    }

    /**
     * Reconcile-only recovery path. Unlike user/foreground wake paths, periodic reconciliation
     * uses a per-process-identity bounded backoff so a permanently failing cgroup write cannot
     * create a 2-second retry storm. A new foreground/manual thaw still uses thawLocked directly.
     */
    private static void retryPendingKernelThawsLocked(AppRecord appRecord) {
        long now = SystemClock.elapsedRealtime();
        boolean retryScheduled = false;
        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord == null || processRecord.isDeathProcess()
                    || !processRecord.needsKernelThaw())
                continue;

            FreezerRetryState.Decision decision = processRecord.acquireThawRetry(now);
            if (decision == FreezerRetryState.Decision.WAIT) {
                Log.d("THAW 恢复退避中: " + processRecord.getProcessName()
                        + " pid=" + processRecord.getPid()
                        + " attempts=" + processRecord.getThawRetryAttempts()
                        + " nextAt=" + processRecord.getNextThawRetryAtMs());
                retryScheduled = true;
                continue;
            }
            if (decision == FreezerRetryState.Decision.EXHAUSTED) {
                if (processRecord.claimThawRetryExhaustionLog()) {
                    Log.e("THAW 恢复重试耗尽，等待显式唤醒或进程生命周期变化: "
                            + processRecord.getProcessName() + " pid=" + processRecord.getPid()
                            + " attempts=" + processRecord.getThawRetryAttempts());
                }
                continue;
            }

            FrozenRW.OperationResult result = FrozenRW.thaw(processRecord);
            if (result == FrozenRW.OperationResult.PROCESS_GONE
                    || result == FrozenRW.OperationResult.IDENTITY_MISMATCH) {
                processRecord.invalidateFreezerOperations();
                processRecord.setFrozen(false);
                processRecord.setManuallyFrozen(false);
                Log.w("THAW 恢复因进程身份失效而终止: pid=" + processRecord.getPid()
                        + " result=" + result);
            } else if (result == FrozenRW.OperationResult.WRITE_ACCEPTED) {
                processRecord.setFrozen(false);
                processRecord.setManuallyFrozen(false);
                Log.w("THAW 恢复请求已提交，等待内核确认: pid=" + processRecord.getPid()
                        + " seq=" + processRecord.getFreezerOperationSequence()
                        + " attempt=" + processRecord.getThawRetryAttempts());
                retryScheduled = true;
            } else {
                Log.e("THAW 恢复写入失败: pid=" + processRecord.getPid()
                        + " result=" + result
                        + " attempt=" + processRecord.getThawRetryAttempts());
                retryScheduled = true;
            }
        }

        syncReportedStateLocked(appRecord);
        if (retryScheduled)
            Log.d(appRecord.getPackageNameWithUser() + " THAW 恢复仍在退避/核验流程中");
    }

    private static boolean hasPendingKernelThawProcess(AppRecord appRecord) {
        if (appRecord == null)
            return false;
        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord != null && !processRecord.isDeathProcess()
                    && processRecord.needsKernelThaw())
                return true;
        }
        return false;
    }

    /**
     * 当前是否「值得」补发一次自动冻结调度: 应用在后台, 没有被定位 / 录音 / VPN / 音频 /
     * 网速保护挡住, 且至少有一个进程按规则应该被冻结.
     *
     * <p>这些判断必须和 {@code freezerLocked} 保持一致: 否则 reconcile 会在「app 被保护挡住
     * 不允许冻结」的情况下每 30 秒补发一次冻结调度, 白跑一遍 Freezer 线程.
     */
    private static boolean canAutoFreezeNow(AppRecord appRecord, AppOptions options) {
        if (appRecord == null || options == null || !options.enabled)
            return false;
        if (appRecord.isProtected() || appRecord.isWhiteListed())
            return false;

        AppState appState = appRecord.getAppState();
        if (appState == null)
            return false;
        if (appState.isVisible())
            return false;
        // 定位 / 录音 / VPN: 与 freezerLocked 一样按应用选项决定是否算「被保护」,
        // 并且同样保留 forceGoogle 语义 (用户允许冻结 Google 服务时这三项不再拦截),
        // 否则「允许冻结 Google」在自动冻结路径上会被误判成「不值得补发」.
        boolean forceGoogle = options.allowFreezeGoogle
                && CommonConstants.isGoogleFamily(appRecord.getPackageName());
        if (!forceGoogle && appState.isLocation() && options.keepLocation)
            return false;
        if (!forceGoogle && appState.isRecording() && options.keepRecording)
            return false;
        if (!forceGoogle && appState.isVpn() && options.keepVpn)
            return false;
        if (appState.isOverlay())
            return false;
        if (appState.isAudio() && options.keepAudio)
            return false;
        // 网速过高时先不补发: 等速率降下来, 下一次 reconcile (2 秒后) 会重新判断.
        if (isNetworkSpeedExempt(options, appState))
            return false;

        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord == null || processRecord.isDeathProcess() || processRecord.isFrozen())
                continue;
            if (shouldFreezeProcessLocked(appRecord, options, processRecord.getProcessName()))
                return true;
        }
        return false;
    }

    /**
     * 网速豁免: 应用当前采样到的网速是否已经达到「先别冻」的程度.
     *
     * <p>三个条件同时成立才算豁免: 应用选项允许 ({@link AppOptions#allowNetworkSpeedExemption})、
     * 全局阈值大于 0 ({@code <= 0} 表示用户关掉了这个功能)、采样速率达到阈值.
     *
     * <p>阈值单位是 KB/s (按 1024 字节算), 采样值是字节/秒, 这里统一换成字节比较.
     *
     * <p>只做判断、不记日志: 它会被每 2 秒一次的配置对齐调用, 在这里打日志会刷屏;
     * 真正「因此延后冻结」的日志由调用方打.
     */
    public static boolean isNetworkSpeedExempt(AppOptions options, AppState appState) {
        if (options == null || appState == null || !options.allowNetworkSpeedExemption)
            return false;
        int thresholdKbps = getNetworkSpeedThresholdKbps();
        if (thresholdKbps <= 0)
            return false;
        return appState.getNetworkSpeedBps() >= thresholdKbps * 1024L;
    }

    /**
     * 全局网速豁免阈值 (KB/s), {@code <= 0} 表示关闭.
     *
     * <p>读取方式与项目里其它 GlobalSettings 用法一致 (直接取 {@link GlobalVars#globalSettings}):
     * 配置还没加载完成 (或 JSON 里被写成 null) 时按「关闭」处理, 避免配置就绪前用默认值误豁免;
     * 手改 JSON 写成负数时由 {@link GlobalSettings#effectiveNetworkSpeedThresholdKbps()} 夹到 0.
     */
    public static int getNetworkSpeedThresholdKbps() {
        GlobalSettings globalSettings = GlobalVars.globalSettings;
        if (globalSettings == null)
            return 0;
        return globalSettings.effectiveNetworkSpeedThresholdKbps();
    }

    public static void temporaryUnfreezeIfNeed(int uid, String reason, long interval) {
        List<AppRecord> appRecords = AppService.getByUid(uid);

        if (appRecords == null || appRecords.isEmpty())
            return;

        for (AppRecord appRecord : appRecords) {
            if (appRecord == null)
                continue;

            temporaryUnfreezeIfNeed(appRecord, reason, interval);
        }
    }

    public static void temporaryUnfreezeIfNeed(String packageName, int userId, String reason, long interval) {
        temporaryUnfreezeIfNeed(AppService.get(packageName, userId), reason, interval);
    }

    /**
     * 推送到达时按包名解冻 (兜底: 调用方拿不到 userId 时用, 解冻该包所有用户的 AppRecord).
     *
     * <p>能用 {@link #temporaryUnfreezeIfNeedByPackage(String, int, String, long)} 时优先它:
     * 主应用和分身 / 工作资料是同一包名的两个独立 AppRecord (UID 不同), 只按包名会把两个都解冻.
     */
    public static void temporaryUnfreezeIfNeedByPackage(String packageName, String reason, long interval) {
        if (packageName == null || packageName.isEmpty())
            return;

        boolean matched = false;
        boolean held = false;
        List<AppRecord> appRecords = AppService.getAll();
        for (AppRecord appRecord : appRecords) {
            if (appRecord == null || !packageName.equals(appRecord.getPackageName()))
                continue;
            matched = true;
            // 系统应用 / 内置保护应用不会冻结, 不需要推送窗口.
            if (appRecord.isProtected())
                continue;
            if (!AppConfigs.isFreezeEnabled(packageName, appRecord.getUserId()))
                continue;
            if (!AppConfigs.getOptions(packageName, appRecord.getUserId()).wakeOnPush)
                continue;
            held = true;
            temporaryUnfreezeIfNeed(appRecord, reason, interval);
        }

        if (!matched || held)
            holdFreezeForPackage(packageName, interval);
    }

    /**
     * 推送到达时按「包名 + 用户」解冻: 只解冻这个用户下的 AppRecord, 不牵连同包的其他用户
     * (主应用 / 分身 / 工作资料各自独立). 窗口也只记在这个用户上.
     */
    public static void temporaryUnfreezeIfNeedByPackage(String packageName, int userId, String reason, long interval) {
        if (packageName == null || packageName.isEmpty())
            return;
        if (userId < 0) {
            // 拿不到用户信息 (例如广播记录里没有 userId 字段): 退回按包名处理所有用户.
            temporaryUnfreezeIfNeedByPackage(packageName, reason, interval);
            return;
        }

        AppRecord appRecord = AppService.get(packageName, userId);
        boolean held = false;
        if (appRecord != null && !appRecord.isProtected()
                && AppConfigs.isFreezeEnabled(packageName, userId)
                && AppConfigs.getOptions(packageName, userId).wakeOnPush) {
            held = true;
            temporaryUnfreezeIfNeed(appRecord, reason, interval);
        }
        // 应用没记录 / 被保护时也要记窗口: 进程还没创建时 ProcessAddHook 会看窗口.
        if (held || appRecord == null)
            holdFreezeForPackage(packageName, userId, interval);
        // 通知横幅诊断: 进程还没创建、拿不到 AppRecord 时也记一次唤醒,
        // 否则这类推送拉起后发的通知在诊断里对不上唤醒时间. wasFrozen 未知记 false.
        if (appRecord == null)
            NotificationWakeRegistry.record(packageName, userId, reason, interval,
                    false, SystemClock.elapsedRealtime());
    }

    /** 记录「包名 + 用户」的推送免冻结窗口 (精确到用户: 分身 / 工作资料的窗口不影响主应用). */
    public static void holdFreezeForPackage(String packageName, int userId, long durationMs) {
        if (packageName == null || packageName.isEmpty())
            return;
        long until = SystemClock.elapsedRealtime() + Math.max(1000L, durationMs);
        FREEZE_HOLD_UNTIL_MS.put(holdKey(packageName, userId), until);
    }

    /**
     * 记录包名的「推送免冻结窗口」(兜底: 调用方拿不到 userId 时用, 对包名下所有用户生效).
     *
     * @deprecated 用 {@link #holdFreezeForPackage(String, int, long)} 精确到用户. 保留给
     *             拿不到 userId 的旧调用 (广播 intent 里没有 user 信息时).
     */
    @Deprecated
    public static void holdFreezeForPackage(String packageName, long durationMs) {
        if (packageName == null || packageName.isEmpty())
            return;
        long until = SystemClock.elapsedRealtime() + Math.max(1000L, durationMs);
        FREEZE_HOLD_UNTIL_MS.put(packageName, until);
    }

    /**
     * 服务启动 / 绑定前解冻 (兜底: 拿不到 userId 时按包名处理所有用户).
     *
     * <p>服务启动非常频繁, 如果对每个启动都排一次冻结消息会拖慢 Freezer 线程;
     * 只有「已经冻结」的应用才需要先解冻, 未冻结的应用本来就能正常启动服务.
     */
    public static void temporaryUnfreezeIfFrozenByPackage(String packageName, String reason, long interval) {
        if (packageName == null || packageName.isEmpty())
            return;

        boolean held = false;
        List<AppRecord> appRecords = AppService.getAll();
        for (AppRecord appRecord : appRecords) {
            if (appRecord == null || !packageName.equals(appRecord.getPackageName()))
                continue;
            if (appRecord.isProtected())
                continue;
            // 不能只看 isFrozen(): 进程级部分冻结时整应用标记可能还是 false,
            // 但文件管理器/provider 所在进程已经被冻住. 启动前解冻必须覆盖这种情况.
            boolean pendingFreeze = FreezerHandler.hasAppMessage(appRecord);
            if (!appRecord.isFrozen() && !appRecord.isReportedFrozen()
                    && !hasFrozenProcess(appRecord) && !pendingFreeze)
                continue;
            temporaryUnfreezeIfNeed(appRecord, reason, interval);
            held = true;
        }

        if (held)
            holdFreezeForPackage(packageName, interval);
    }

    /** 服务启动 / 绑定前解冻 (精确到用户): 只动「包名 + 用户」自己, 不牵连同包其他用户. */
    public static void temporaryUnfreezeIfFrozenByPackage(String packageName, int userId, String reason, long interval) {
        if (packageName == null || packageName.isEmpty())
            return;
        if (userId < 0) {
            temporaryUnfreezeIfFrozenByPackage(packageName, reason, interval);
            return;
        }
        AppRecord appRecord = AppService.get(packageName, userId);
        if (appRecord == null || appRecord.isProtected())
            return;
        if (!appRecord.isFrozen() && !appRecord.isReportedFrozen() && !hasFrozenProcess(appRecord))
            return;
        temporaryUnfreezeIfNeed(appRecord, reason, interval);
        holdFreezeForPackage(packageName, userId, interval);
    }


    /**
     * 距推送免冻结窗口结束还剩多少毫秒; 0 表示没有窗口 / 已过期.
     *
     * <p>先查 `包名#userId` 的精确窗口; 没有时再查裸包名窗口 (只有拿不到用户信息时才写入).
     */
    private static long freezeHoldRemaining(String packageName, int userId) {
        if (packageName == null || packageName.isEmpty())
            return 0L;
        long now = SystemClock.elapsedRealtime();
        String key = holdKey(packageName, userId);
        Long until = FREEZE_HOLD_UNTIL_MS.get(key);
        if (until != null) {
            long remaining = until - now;
            if (remaining > 0L)
                return remaining;
            FREEZE_HOLD_UNTIL_MS.remove(key);
        }
        until = FREEZE_HOLD_UNTIL_MS.get(packageName);
        if (until == null)
            return 0L;
        long remaining = until - now;
        if (remaining <= 0L) {
            FREEZE_HOLD_UNTIL_MS.remove(packageName);
            return 0L;
        }
        return remaining;
    }

    /**
     * 通知横幅诊断用: 把一次临时解冻唤醒记进 {@link NotificationWakeRegistry}.
     * 只写登记表, 不打日志、不做 I/O、不影响任何解冻判定; 定位横幅问题后可整体移除.
     */
    private static void recordWakeForDiag(AppRecord appRecord, String reason, long interval) {
        try {
            boolean wasFrozen = appRecord.isFrozen() || appRecord.isReportedFrozen()
                    || hasFrozenOrPendingThawProcess(appRecord);
            NotificationWakeRegistry.record(appRecord.getPackageName(), appRecord.getUserId(),
                    reason, interval, wasFrozen, SystemClock.elapsedRealtime());
        } catch (Throwable ignored) {
            // 诊断登记失败绝不能影响解冻本身.
        }
    }

    /**
     * 应用被外部事件 (Binder / 广播 / 媒体按键等) 唤醒时的临时解冻.
     *
     * <p>关键点: **解冻这一步永远要做**, 只有「解冻后再重新安排冻结」受应用选项控制.
     * 否则用户关掉某个应用的「参与自动冻结」后, 该应用仍然冻着, 而所有唤醒路径都被跳过,
     * 在依赖 Binder 解冻的 ROM (小米 Greeze / OPlus Hans / ReKernel) 上会表现为打不开 / ANR.
     */
    public static void temporaryUnfreezeIfNeed(AppRecord appRecord, String reason, long interval) {
        if (appRecord == null || appRecord.isProtected())
            return;

        // 通知横幅诊断: 记录最近唤醒 (只写登记表, 不影响解冻判定).
        recordWakeForDiag(appRecord, reason, interval);

        // v1.2.3: 白名单绝对不冻, 唤醒时只需要解冻历史残留, 不再重新安排冻结.
        if (appRecord.isWhiteListed()) {
            if (hasFrozenProcess(appRecord) || appRecord.isFrozen() || appRecord.isReportedFrozen()) {
                synchronized (LOCK) {
                    Log.i(appRecord.getPackageNameWithUser() + " 是白名单, " + reason + " 解冻全部进程");
                    thawLocked(appRecord);
                }
            }
            return;
        }

        holdFreezeForPackage(appRecord.getPackageName(), appRecord.getUserId(), interval);
        synchronized (LOCK) {
            if (appRecord.isFrozen())
                Log.i(appRecord.getPackageNameWithUser() + " " + reason);

            // 部分冻结 / 只是有零散冻结进程时也要解冻, 保证唤醒事件不会被冻住的进程挡住.
            thawLocked(appRecord);

            if (!hasFrozenProcess(appRecord)
                    && !hasPendingKernelThawProcess(appRecord)
                    && AppConfigs.isFreezeEnabled(appRecord.getPackageName(), appRecord.getUserId()))
                FreezerHandler.sendFreezeMessageIgnoreMessages(appRecord, interval);
        }
    }

    /**
     * 唤醒路径的「无锁快速解冻」: 只做必须立刻生效的 cgroup 写, 记账 / 上报全部丢给 Freezer 线程.
     *
     * <p>专门给运行在**系统关键锁**里的 hook 用 (例如 {@code ActivityRecord.setState} 跑在
     * WindowManagerGlobalLock 里, 进程死亡的 {@code ProcessList.removeProcessNameLocked} 跑在
     * AMS 锁里). 这些线程一旦去抢 {@link #LOCK}, 就可能和 Freezer 线程 / 2 秒一次的对齐线程
     * 形成 ABBA: 系统锁线程等 Freezer 锁, Freezer 锁持有者又在做 cgroup I/O / 系统服务的
     * binder 调用. 这里把「解冻」这个必须同步完成的动作压缩成几次 cgroup 文件写, 不拿全局锁.
     *
     * <p>线程安全: {@code AppRecord.processRecords} 是 CopyOnWriteArrayList, 跨线程遍历安全;
     * 进程 / 应用的 frozen 标记是 volatile boolean, 允许稍后由 Freezer 线程补齐.
     */
    public static void temporaryUnfreezeFast(AppRecord appRecord, String reason, long interval) {
        if (appRecord == null || appRecord.isProtected())
            return;

        // 通知横幅诊断: 记录最近唤醒. 登记表清理限频, 系统锁内只做一次 map 写入.
        recordWakeForDiag(appRecord, reason, interval);

        // 先取消排队中的冻结消息, 否则刚解冻又会按原计划冻回去.
        FreezerHandler.removeAppMessage(appRecord);

        boolean anyThawed = false;
        for (ProcessRecord processRecord : appRecord.getProcessRecords()) {
            if (processRecord == null || processRecord.isDeathProcess()
                    || (!processRecord.isFrozen() && !processRecord.needsKernelThaw()))
                continue;
            // 显式唤醒是新的恢复信号，不受周期 reconcile 的耗尽预算限制。
            processRecord.resetThawRetry();
            // 只写 cgroup.freeze=0, 这是「进程能不能响应 resume 事务」的唯一关键动作.
            FrozenRW.OperationResult result = FrozenRW.thaw(processRecord);
            if (result == FrozenRW.OperationResult.WRITE_ACCEPTED
                    || result == FrozenRW.OperationResult.PROCESS_GONE
                    || result == FrozenRW.OperationResult.IDENTITY_MISMATCH) {
                if (result == FrozenRW.OperationResult.PROCESS_GONE
                        || result == FrozenRW.OperationResult.IDENTITY_MISMATCH)
                    processRecord.invalidateFreezerOperations();
                processRecord.setFrozen(false);
                processRecord.setManuallyFrozen(false);
                anyThawed = true;
            } else {
                Log.w("快速解冻失败，保留冻结标记: " + processRecord.getProcessName()
                        + " pid=" + processRecord.getPid() + " result=" + result);
            }
        }

        boolean wasFrozen = appRecord.isFrozen();
        if (anyThawed)
            appRecord.setFrozen(false);

        // 记账 (清 frozenSince / 子进程退避 / 上报 unfrozen / 重新安排冻结) 放到 Freezer 线程,
        // 绝不能在调用方持有的系统锁里做。即使本次快路径没看到冻结标记，也必须排队：
        // freezerLocked 可能正处于「检查标记后、写 cgroup 前」的窗口。
        FreezerHandler.handler.post(() -> afterFastThaw(appRecord, reason, interval));
    }

    /** {@link #temporaryUnfreezeFast} 的收尾, 只在 Freezer 线程执行. */
    private static void afterFastThaw(AppRecord appRecord, String reason, long interval) {
        if (appRecord == null)
            return;
        if (appRecord.isProtected() || appRecord.isWhiteListed()) {
            synchronized (LOCK) {
                thawLocked(appRecord);
            }
            return;
        }
        synchronized (LOCK) {
            // 快路径可能与已经出队的冻结任务并发；拿到锁后再解一次，收敛实际 cgroup 状态。
            thawLocked(appRecord);
            if (!hasFrozenProcess(appRecord) && !hasPendingKernelThawProcess(appRecord)
                    && AppConfigs.isFreezeEnabled(appRecord.getPackageName(), appRecord.getUserId()))
                FreezerHandler.sendFreezeMessageIgnoreMessages(appRecord, interval);
        }
        Log.d(appRecord.getPackageNameWithUser() + " " + reason + " (快速解冻)");
    }
}
