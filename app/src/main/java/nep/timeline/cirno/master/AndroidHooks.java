package nep.timeline.cirno.master;

import android.os.Build;
import android.os.FileObserver;

import nep.timeline.cirno.configs.ConfigFileObserver;
import nep.timeline.cirno.hooks.android.activity.ActivityLaunchThawHook;
import nep.timeline.cirno.hooks.android.activity.ActivityManagerServiceHook;
import nep.timeline.cirno.hooks.android.activity.ActivityResumeThawHook;
import nep.timeline.cirno.hooks.android.activity.ActivityStatsHook;
import nep.timeline.cirno.hooks.android.activity.ContentProviderThawHook;
import nep.timeline.cirno.hooks.android.activity.ServiceStartHook;
import nep.timeline.cirno.hooks.android.alarms.AlarmManagerService;
import nep.timeline.cirno.hooks.android.anr.ANRErrorStateHook;
import nep.timeline.cirno.hooks.android.anr.ANRHelperHooks;
import nep.timeline.cirno.hooks.android.anr.ANRHook;
import nep.timeline.cirno.hooks.android.audio.AudioStateHook;
import nep.timeline.cirno.hooks.android.audio.PlayerBanHook;
import nep.timeline.cirno.hooks.android.audio.SendMediaButtonHook;
import nep.timeline.cirno.hooks.android.autofill.AutofillManagerServiceImplHook;
import nep.timeline.cirno.hooks.android.autofill.AutofillSessionRemoveHook;
import nep.timeline.cirno.hooks.android.binder.HansKernelUnfreezeHook;
import nep.timeline.cirno.hooks.android.binder.MilletBinderTransHook;
import nep.timeline.cirno.hooks.android.broadcast.BroadcastDeliveryHook;
import nep.timeline.cirno.hooks.android.broadcast.BroadcastIntentHook;
import nep.timeline.cirno.hooks.android.broadcast.BroadcastSkipHook;
import nep.timeline.cirno.hooks.android.credentials.CredentialManagerServiceImplHook;
import nep.timeline.cirno.hooks.android.credentials.CredentialRequestSessionFinishHook;
import nep.timeline.cirno.hooks.android.input.InputMethodManagerService;
import nep.timeline.cirno.hooks.android.intent.PendingIntentHook;
import nep.timeline.cirno.hooks.android.location.ListenerRegisterHook;
import nep.timeline.cirno.hooks.android.location.ListenerUnregisterHook;
import nep.timeline.cirno.hooks.android.network.NetworkManagerHook;
import nep.timeline.cirno.hooks.android.notification.NotificationEnqueueDiagHook;
import nep.timeline.cirno.hooks.android.optimizer.CacheEnableFreezerHook;
import nep.timeline.cirno.hooks.android.optimizer.CacheUseFreezerHook;
import nep.timeline.cirno.hooks.android.process.ProcessAddHook;
import nep.timeline.cirno.hooks.android.process.ProcessRemoveHook;
import nep.timeline.cirno.hooks.android.recorder.RecorderEventHook;
import nep.timeline.cirno.hooks.android.recorder.ReleaseRecorderHook;
import nep.timeline.cirno.hooks.android.signal.SendSignalHook;
import nep.timeline.cirno.hooks.android.signal.SendSignalQuietHook;
import nep.timeline.cirno.hooks.android.vpn.VpnStateHook;
import nep.timeline.cirno.hooks.android.wakelock.WakeLockHook;
import nep.timeline.cirno.hooks.android.window.WindowAddHook;
import nep.timeline.cirno.hooks.android.window.WindowAppOpStateInitHook;
import nep.timeline.cirno.hooks.android.window.WindowAppOpVisibilityHook;
import nep.timeline.cirno.hooks.android.window.WindowRemoveHook;
import nep.timeline.cirno.hooks.android.window.WindowViewVisibilityHook;
import nep.timeline.cirno.log.Log;
import nep.timeline.cirno.memory.MemoryService;
import nep.timeline.cirno.runtime.RuntimeStateService;
import nep.timeline.cirno.services.BinderService;
import nep.timeline.cirno.services.RekernelXService;

public class AndroidHooks {
    public static void start(ClassLoader classLoader) {
        // Config
        FileObserver fileObserver = new ConfigFileObserver();
        fileObserver.startWatching();

        // 文件选择器 / 默认文档处理者的名单在后台线程预计算:
        // 冻结核心里会调 FilePickerGuard.isFilePicker(), 那里不能做 binder 查询 (见该类注释).
        nep.timeline.cirno.utils.FilePickerGuard.start();

        // Cached
        new CacheEnableFreezerHook(classLoader);
        new CacheUseFreezerHook(classLoader);
        // ANR
        new ANRHook(classLoader);
        new ANRErrorStateHook(classLoader);
        new ANRHelperHooks(classLoader);
        // Signal
        new SendSignalHook(classLoader);
        new SendSignalQuietHook(classLoader);
        // Audio
        new AudioStateHook(classLoader);
        new PlayerBanHook(classLoader);
        new SendMediaButtonHook(classLoader);
        // Location
        new ListenerRegisterHook(classLoader);
        new ListenerUnregisterHook(classLoader);
        // InputMethod
        new InputMethodManagerService(classLoader);
        // Autofill / Credential: 会话期间解冻 provider, 会话结束后重新冻结
        new AutofillManagerServiceImplHook(classLoader);
        new AutofillSessionRemoveHook(classLoader);
        new CredentialManagerServiceImplHook(classLoader);
        new CredentialRequestSessionFinishHook(classLoader);
        // Network
        new NetworkManagerHook(classLoader);
        // Alarms
        new AlarmManagerService(classLoader);
        // Broadcast
        new BroadcastIntentHook(classLoader);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM)
            new BroadcastDeliveryHook(classLoader);
        else
            new BroadcastSkipHook(classLoader);
        // WakeLock
        new WakeLockHook(classLoader);
        // Activity
        new ActivityManagerServiceHook(classLoader);
        new ActivityStatsHook(classLoader);
        // 启动 Activity / 查询 ContentProvider / 返回结果前解冻目标进程.
        // 必须在 ActivityStatsHook 之后安装: 结果返回时要用它维护的 token -> AppRecord 映射.
        new ActivityLaunchThawHook(classLoader);
        // 恢复已有任务 (最近任务 / 返回手势 / 切回应用) 前解冻: 冻结进程无法响应 resume 事务,
        // 不解冻就会表现为「切回来画面卡死」. 这是这条路径上的主修 hook.
        new ActivityResumeThawHook(classLoader);
        new ContentProviderThawHook(classLoader);
        // 服务启动 / 绑定唤醒 (推送 service / 后台任务)
        new ServiceStartHook(classLoader);
        // Process
        new ProcessAddHook(classLoader);
        new ProcessRemoveHook(classLoader);
        // Binder
        new HansKernelUnfreezeHook(classLoader);
        new MilletBinderTransHook(classLoader);
        // Recorder
        new RecorderEventHook(classLoader);
        new ReleaseRecorderHook(classLoader);
        // Vpn
        new VpnStateHook(classLoader);
        // Overlay / 悬浮窗: addWindow 不等于可见, 需要结合 setViewVisibility + AppOps
        new WindowAddHook(classLoader);
        new WindowViewVisibilityHook(classLoader);
        new WindowAppOpStateInitHook(classLoader);
        new WindowAppOpVisibilityHook(classLoader);
        new WindowRemoveHook(classLoader);
        // Intent
        new PendingIntentHook(classLoader);
        // 通知横幅丢失诊断: 只记录相关通知的入队状态 (NotifDiag 日志行),
        // 不修改通知、不拦截入队; 定位后整体移除.
        new NotificationEnqueueDiagHook(classLoader);
        // ReKernel-X (Generic Netlink rekernel_x2), 新的主通道.
        RekernelXService.start();
        // 旧 ReKernel 文本协议作为回退: 等 ReKernel-X 连接结果出来, 失败才启旧通道.
        // 两个通道只能开一个: 同时在线会重复解冻.
        Thread fallback = new Thread(() -> {
            // 60 秒内连上就不再启用旧通道 (开机时 system_server 可能还没起完, connect 可能慢).
            for (int i = 0; i < 600 && !RekernelXService.isConnected(); i++) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ignored) {
                    return;
                }
            }
            if (!RekernelXService.isConnected()) {
                Log.i("RekernelX 未连接, 回退到旧 ReKernel 通道");
                BinderService.start(classLoader);
            }
        }, "RekernelX-Fallback");
        fallback.start();
        // Memory
        MemoryService.start();
        // Runtime state (冻结状态显示 / 手动进程冻结通道)
        RuntimeStateService.start();
        // 开机兜底: 从 Settings 恢复当前输入法并解冻; 只靠 hook 的话, 开机后直接点输入框
        // 时 currentInputMethodApp 还是 null, 第三方输入法会被当普通后台应用冻结.
        nep.timeline.cirno.utils.InputMethodData.initFromSettingsWithRetry();
    }
}
