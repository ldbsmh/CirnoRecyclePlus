package nep.timeline.cirno.utils;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import nep.timeline.cirno.services.ActivityManagerService;
import nep.timeline.cirno.threads.Handlers;

/**
 * 文件选择器 / 文档提供器保护.
 *
 * <p>文件选择链路不是普通后台应用: 文件管理器或文档提供器进程一旦被 cgroup 冻住,
 * 系统启动它的 Activity / 查询它的 ContentProvider 时就会一直等, 用户看到的是
 * 「刚点开文件管理器就卡住」. 这里把常见文件选择器和当前默认文档选择器整体排除在
 * 自动冻结之外.
 *
 * <p><b>线程 / 锁约束 (v2.0.3 起, 重要)</b>: {@link #isFilePicker(String)} 会被
 * {@code AppRecord.isProtected()} 调用, 而后者可能在 AMS 锁 / WindowManagerGlobalLock
 * 里被调用 —— 所以这里**绝对不能**做同步 binder 查询或加锁.
 * 默认处理者的解析放在 {@link #start()} 调度的后台线程里预计算, 读侧只看 volatile 集合.
 * (v2.0.2 及以前是在 isFilePicker 里 synchronized + PackageManager.resolveActivity,
 * 和 Freezer 全局锁、AMS/WMS 锁叠在一起时会形成死锁, 见 DEVELOPMENT.md 的「锁顺序」章节.)
 */
public final class FilePickerGuard {
    private static final long REFRESH_INTERVAL_MS = 60_000L;
    /** 系统还没就绪 (AMS Context / PackageManager 拿不到) 时的重试间隔. */
    private static final long RETRY_INTERVAL_MS = 5_000L;

    /** 常见文件管理器 / 文档提供器; 系统应用本来也会被 isSystemApp 挡住, 这里主要覆盖 OEM / 第三方. */
    private static final Set<String> KNOWN_PICKERS = Set.of(
            "com.android.documentsui",
            "com.google.android.documentsui",
            "com.android.filemanager",
            "com.android.providers.media",
            "com.android.providers.media.module",
            "com.google.android.providers.media.module",
            "com.android.providers.downloads",
            "com.android.externalstorage",
            "com.miui.filemanager",
            "com.mi.android.globalFileexplorer",
            "com.coloros.filemanager",
            "com.oplus.filemanager",
            "com.oneplus.filemanager",
            "com.realme.filemanager",
            "com.sec.android.app.myfiles",
            "com.google.android.apps.nbu.files",
            "com.estrongs.android.pop",
            "com.ghisler.android.TotalCommander",
            "bin.mt.plus"
    );

    /** 后台线程解析出来的「默认处理者」集合; 只整体替换, 读侧无锁. */
    private static volatile Set<String> resolvedPickers = Collections.emptySet();

    /** 防止重复排队刷新. */
    private static final AtomicBoolean REFRESH_SCHEDULED = new AtomicBoolean(false);

    private FilePickerGuard() {
    }

    /**
     * 模块启动时调用一次: 在后台线程把「默认文件选择器」解析出来, 之后每分钟刷新一次.
     *
     * <p>由 {@code AndroidHooks.start()} 调用; 不调用也能工作 (只是默认处理者解析不到).
     */
    public static void start() {
        scheduleRefresh(2_000L);
    }

    /** 这个包是不是文件选择器 / 文档提供器. 纯内存判断, 可以在任意锁里调用. */
    public static boolean isFilePicker(String packageName) {
        if (packageName == null || packageName.isEmpty())
            return false;
        if (KNOWN_PICKERS.contains(packageName))
            return true;
        return resolvedPickers.contains(packageName);
    }

    private static void scheduleRefresh(long delayMs) {
        if (!REFRESH_SCHEDULED.compareAndSet(false, true))
            return;
        Handlers.runtime.postDelayed(FilePickerGuard::refreshOnce, Math.max(0L, delayMs));
    }

    /** 只在后台 Handler 线程执行: 这里允许做 PackageManager 查询. */
    private static void refreshOnce() {
        boolean ready = false;
        Set<String> pickers = new HashSet<>();
        try {
            Context context = ActivityManagerService.getContext();
            if (context != null) {
                PackageManager packageManager = context.getPackageManager();
                if (packageManager != null) {
                    addResolved(packageManager, pickers, Intent.ACTION_GET_CONTENT);
                    addResolved(packageManager, pickers, Intent.ACTION_OPEN_DOCUMENT);
                    addResolved(packageManager, pickers, Intent.ACTION_CREATE_DOCUMENT);
                    ready = true;
                }
            }
        } catch (Throwable ignored) {
            // 系统还没就绪 / PackageManager 暂时不可用: 保持上一次的结果, 稍后重试.
        }

        if (ready && !pickers.isEmpty()) {
            resolvedPickers = Collections.unmodifiableSet(pickers);
            REFRESH_SCHEDULED.set(false);
            scheduleRefresh(REFRESH_INTERVAL_MS);
        } else {
            REFRESH_SCHEDULED.set(false);
            scheduleRefresh(RETRY_INTERVAL_MS);
        }
    }

    private static void addResolved(PackageManager packageManager, Set<String> out, String action) {
        try {
            Intent intent = new Intent(action);
            intent.addCategory(Intent.CATEGORY_DEFAULT);
            intent.setType("*/*");
            ResolveInfo info = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY);
            if (info != null && info.activityInfo != null && info.activityInfo.packageName != null)
                out.add(info.activityInfo.packageName);
        } catch (Throwable ignored) {
        }
    }
}
