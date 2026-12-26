package nep.timeline.cirno.hooks.android.notification;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.content.Context;
import android.os.Binder;
import android.os.PowerManager;
import android.os.SystemClock;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import nep.timeline.cirno.configs.checkers.AppConfigs;
import nep.timeline.cirno.entity.AppRecord;
import nep.timeline.cirno.log.Log;
import nep.timeline.cirno.log.XposedLog;
import nep.timeline.cirno.reflect.CakeHooker;
import nep.timeline.cirno.reflect.CakeReflection;
import nep.timeline.cirno.services.ActivityManagerService;
import nep.timeline.cirno.services.AppService;
import nep.timeline.cirno.services.FreezerService;
import nep.timeline.cirno.services.NotificationWakeRegistry;

/**
 * 通知横幅丢失诊断 hook: 只记录, 绝不修改通知对象、绝不拦截或延迟入队.
 *
 * <p>背景: 冻结应用经推送 / ReKernel-X 唤醒后几分钟才收到通知, 且丢失横幅只剩状态栏图标.
 * 横幅是在通知发布那一刻被判掉的 (渠道重要性 / silent 标记 / 只提醒一次的更新 / 分组静默 /
 * cooldown 等), 本 hook 在入队入口把每条相关通知的全部判定字段打成一行 {@code NotifDiag}
 * 日志, 一次真机复现即可锁定是哪道门. 定位后本 hook 应整体移除.
 *
 * <p>Hook 点: 优先 {@code NotificationManagerService$BinderService.enqueueNotificationWithTag}
 * (应用自发与推送代发都走 INotificationManager, 且 before 回调里 Binder callingUid/Pid
 * 还有效, 能区分代发); 类名/签名各版本可能不同, 按方法名扫描全部匹配重载、参数按类型解析.
 * 找不到时退而 hook {@code NotificationManagerService.enqueueNotificationInternal} 全部重载
 * (系统内部直发也覆盖, 但 callingUid/Pid 只能从参数里取). 安装失败只打日志, 不影响启动.
 *
 * <p>只记录参与自动冻结、且最近 15 分钟被唤醒过或当前仍冻结的应用, 避免刷屏.
 * 回调里所有异常吞掉只打日志; 渠道重要性反射拿不到就写 unknown.
 */
public class NotificationEnqueueDiagHook {
    private static final String NMS_CLASS = "com.android.server.notification.NotificationManagerService";
    private static final String BINDER_SERVICE_CLASS = NMS_CLASS + "$BinderService";

    private final NotificationDiagPolicy.SeenRegistry seenRegistry =
            new NotificationDiagPolicy.SeenRegistry();
    private final NotificationDiagPolicy.BurstRegistry burstRegistry =
            new NotificationDiagPolicy.BurstRegistry();

    public NotificationEnqueueDiagHook(ClassLoader classLoader) {
        try {
            int hooked = hookBinderService(classLoader);
            String entry = "BinderService.enqueueNotificationWithTag";
            if (hooked == 0) {
                hooked = hookEnqueueInternal(classLoader);
                entry = "NotificationManagerService.enqueueNotificationInternal";
            }
            if (hooked == 0)
                Log.w("NotifDiag 诊断 Hook 安装失败: 未找到通知入队入口 (BinderService/enqueueNotificationInternal 均无匹配方法)");
            else
                Log.i("NotifDiag 诊断 Hook 安装成功: 入口=" + entry + " 方法数=" + hooked);
        } catch (Throwable throwable) {
            XposedLog.e("安装 NotifDiag 诊断 Hook 失败, 异常:", throwable);
            Log.e("安装 NotifDiag 诊断 Hook 失败", throwable);
        }
    }

    /**
     * 主入口: BinderService 的 enqueueNotificationWithTag 全部重载.
     * BinderService 类名对不上时, 扫描 NMS 的全部内部类找同名方法.
     *
     * @return 成功 hook 的方法数
     */
    private int hookBinderService(ClassLoader classLoader) {
        List<Class<?>> candidates = new ArrayList<>();
        Class<?> binderService = CakeReflection.findClassIfExists(BINDER_SERVICE_CLASS, classLoader);
        if (binderService != null)
            candidates.add(binderService);
        Class<?> nms = CakeReflection.findClassIfExists(NMS_CLASS, classLoader);
        if (nms != null) {
            for (Class<?> inner : nms.getDeclaredClasses()) {
                if (inner != binderService)
                    candidates.add(inner);
            }
        }

        int hooked = 0;
        for (Class<?> candidate : candidates) {
            for (Method method : candidate.getDeclaredMethods()) {
                String name = method.getName();
                if (!name.equals("enqueueNotificationWithTag")
                        && !name.equals("enqueueNotificationWithTagAsUser"))
                    continue;
                if (hookMethod(method))
                    hooked++;
            }
            // 在某个内部类上找到入口就够了, 不要重复 hook 其它内部类的同名方法.
            if (hooked > 0)
                break;
        }
        return hooked;
    }

    /** 兜底入口: NMS.enqueueNotificationInternal 全部重载. */
    private int hookEnqueueInternal(ClassLoader classLoader) {
        Class<?> nms = CakeReflection.findClassIfExists(NMS_CLASS, classLoader);
        if (nms == null)
            return 0;
        int hooked = 0;
        for (Method method : nms.getDeclaredMethods()) {
            if (!method.getName().equals("enqueueNotificationInternal"))
                continue;
            if (hookMethod(method))
                hooked++;
        }
        return hooked;
    }

    private boolean hookMethod(Method method) {
        Class<?>[] paramTypes = method.getParameterTypes();
        String[] typeNames = new String[paramTypes.length];
        for (int i = 0; i < paramTypes.length; i++)
            typeNames[i] = paramTypes[i].getName();
        NotificationDiagPolicy.ArgShape shape = NotificationDiagPolicy.parseArgShape(typeNames);
        if (shape == null || shape.pkgIdx < 0)
            return false;
        try {
            CakeHooker.hookBefore(method, callback -> handle(callback, shape));
            return true;
        } catch (Throwable throwable) {
            Log.w("NotifDiag hook 方法失败: " + method.getDeclaringClass().getName()
                    + "#" + method.getName(), throwable);
            return false;
        }
    }

    private void handle(CakeHooker.BeforeHookCallback callback,
                        NotificationDiagPolicy.ArgShape shape) {
        try {
            Object[] args = callback.getArgs();
            String pkg = stringArg(args, shape.pkgIdx);
            if (pkg == null || pkg.isEmpty())
                return;
            Object notificationObj = shape.notificationIdx < args.length
                    ? args[shape.notificationIdx] : null;
            if (!(notificationObj instanceof Notification))
                return;
            Notification notification = (Notification) notificationObj;
            int userId = intArg(args, shape.userIdx, 0);
            int id = intArg(args, shape.idIdx, 0);
            String tag = stringArg(args, shape.tagIdx);
            String opPkg = stringArg(args, shape.opPkgIdx);

            // 只关心参与自动冻结的应用; 其余通知连登记都不做, 保持热路径轻量.
            if (!AppConfigs.isFreezeEnabled(pkg, userId))
                return;

            long nowMs = SystemClock.elapsedRealtime();
            // seen/burst 对全部参与冻结的应用登记 (不只相关通知), 这样「更新」近似和
            // 突发计数不依赖唤醒时机; 登记表有界, 只是 map 操作.
            long seenAgeMs = seenRegistry.markSeen(
                    pkg + "#" + userId + "|" + tag + "|" + id, nowMs);
            int prior60s = burstRegistry.markAndCountPrior(pkg + "#" + userId, nowMs);

            NotificationWakeRegistry.WakeInfo wake =
                    NotificationWakeRegistry.recent(pkg, userId, nowMs);
            NotificationWakeRegistry.WakeInfo frozenWake =
                    NotificationWakeRegistry.recentFrozen(pkg, userId, nowMs);
            AppRecord appRecord = AppService.get(pkg, userId);
            boolean currentlyFrozen = appRecord != null
                    && (appRecord.isFrozen() || appRecord.isReportedFrozen()
                    || FreezerService.hasFrozenOrPendingThawProcess(appRecord));
            if (!NotificationDiagPolicy.isRelevant(true,
                    wake != null || frozenWake != null, currentlyFrozen))
                return;

            logDiag(callback.getThisObject(), pkg, userId, opPkg, tag, id, notification,
                    shape, args, wake, frozenWake,
                    appRecord == null ? -1 : appRecord.getUid(),
                    currentlyFrozen, seenAgeMs, prior60s, nowMs);
        } catch (Throwable ignored) {
            // Hook 回调里的异常绝对不能抛回 system_server, 也不能影响通知入队.
        }
    }

    private void logDiag(Object thisObject, String pkg, int userId, String opPkg,
                         String tag, int id, Notification notification,
                         NotificationDiagPolicy.ArgShape shape, Object[] args,
                         NotificationWakeRegistry.WakeInfo wake,
                         NotificationWakeRegistry.WakeInfo frozenWake, int appRecordUid,
                         boolean currentlyFrozen,
                         long seenAgeMs, int prior60s, long nowMs) {
        // callingUid/Pid: enqueueNotificationInternal 从参数取; Binder 入口在 before
        // 回调里 Binder 身份还有效 (区分应用自发还是推送服务代发).
        int callingUid = intArg(args, shape.callingUidIdx, -1);
        int callingPid = intArg(args, shape.callingPidIdx, -1);
        if (callingUid < 0) {
            try {
                callingUid = Binder.getCallingUid();
                callingPid = Binder.getCallingPid();
            } catch (Throwable ignored) {
                callingUid = -1;
                callingPid = -1;
            }
        }

        int flags = notification.flags;
        boolean onlyAlertOnce = (flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0;
        boolean groupSummary = (flags & Notification.FLAG_GROUP_SUMMARY) != 0;
        boolean autoCancel = (flags & Notification.FLAG_AUTO_CANCEL) != 0;
        boolean ongoing = (flags & Notification.FLAG_ONGOING_EVENT) != 0;
        boolean foregroundService = (flags & Notification.FLAG_FOREGROUND_SERVICE) != 0;

        String channelId = safeChannelId(notification);
        int targetUid = NotificationDiagPolicy.chooseTargetUid(
                pkg, opPkg, callingUid, appRecordUid);
        ChannelLookup channel = channelImportance(
                thisObject, pkg, opPkg, userId, targetUid, channelId);
        int channelImportance = channel.importance;

        Boolean silent = reflectSilent(notification);
        String group = safeGroup(notification);
        int groupAlertBehavior = safeGroupAlertBehavior(notification);
        Boolean suppressGrouping = reflectSuppressGrouping(notification);
        boolean suppress = suppressGrouping != null ? suppressGrouping
                : NotificationDiagPolicy.suppressAlertingDueToGrouping(
                        group, groupAlertBehavior, groupSummary);

        long whenAgeSec = notification.when > 0L
                ? (System.currentTimeMillis() - notification.when) / 1000L : -1L;
        long wakeAgeSec = wake == null ? -1L : (nowMs - wake.atMs) / 1000L;
        long frozenWakeAgeSec = frozenWake == null ? -1L : (nowMs - frozenWake.atMs) / 1000L;
        long seenAgeSec = seenAgeMs < 0L ? -1L : seenAgeMs / 1000L;

        String gate = NotificationDiagPolicy.guessGates(
                silent != null, silent != null && silent,
                onlyAlertOnce, seenAgeMs >= 0L,
                groupSummary, suppress, foregroundService,
                channelImportance, whenAgeSec, prior60s);

        Log.i("NotifDiag pkg=" + pkg
                + " user=" + userId
                + " callingUid=" + callingUid
                + " callingPid=" + callingPid
                + " targetUid=" + targetUid
                + " opPkg=" + sanitize(opPkg)
                + " tag=" + sanitize(tag)
                + " id=" + id
                + " channel=" + sanitize(channelId)
                + " channelImportance=" + (channelImportance
                        == NotificationDiagPolicy.IMPORTANCE_UNKNOWN
                        ? "unknown" : String.valueOf(channelImportance))
                + " channelLookup=" + channel.lookup
                + " flags=0x" + Integer.toHexString(flags)
                + " onlyAlertOnce=" + onlyAlertOnce
                + " groupSummary=" + groupSummary
                + " autoCancel=" + autoCancel
                + " ongoing=" + ongoing
                + " fgService=" + foregroundService
                + " silent=" + (silent == null ? "unknown" : silent)
                + " group=" + sanitize(group)
                + " groupAlertBehavior=" + groupAlertBehavior
                + " suppressGrouping=" + suppress
                + " category=" + sanitize(notification.category)
                + " priority=" + notification.priority
                + " whenAgeSec=" + whenAgeSec
                + " wakeAgeSec=" + wakeAgeSec
                + " wakeReason=" + (wake == null ? "-" : sanitize(wake.reason))
                + " wakeWindowMs=" + (wake == null ? -1L : wake.windowMs)
                + " wakeWasFrozen=" + (wake != null && wake.wasFrozen)
                + " frozenWakeAgeSec=" + frozenWakeAgeSec
                + " frozenWakeReason=" + (frozenWake == null ? "-" : sanitize(frozenWake.reason))
                + " frozenWakeWindowMs=" + (frozenWake == null ? -1L : frozenWake.windowMs)
                + " currentlyFrozen=" + currentlyFrozen
                + " seenBefore=" + (seenAgeMs >= 0L)
                + " seenAgeSec=" + seenAgeSec
                + " prior60s=" + prior60s
                + " zenMode=" + zenMode(thisObject)
                + " screenInteractive=" + boolOrUnknown(screenInteractive())
                + " keyguardLocked=" + boolOrUnknown(keyguardLocked())
                + " gate=" + gate);
    }

    // ---------------------------------------------------------------- 字段读取

    private static String stringArg(Object[] args, int idx) {
        if (idx < 0 || idx >= args.length)
            return null;
        Object value = args[idx];
        return value instanceof String ? (String) value : null;
    }

    private static int intArg(Object[] args, int idx, int fallback) {
        if (idx < 0 || idx >= args.length)
            return fallback;
        Object value = args[idx];
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    private static String sanitize(String value) {
        if (value == null || value.isEmpty())
            return "-";
        return value.replaceAll("\\s+", "_");
    }

    private static String safeChannelId(Notification notification) {
        try {
            return notification.getChannelId();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String safeGroup(Notification notification) {
        try {
            return notification.getGroup();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int safeGroupAlertBehavior(Notification notification) {
        try {
            return notification.getGroupAlertBehavior();
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** isSilent() 是 @hide; 反射不到再试 mSilent/silent 字段, 都没有返回 null. */
    private static Boolean reflectSilent(Notification notification) {
        try {
            Method method = notification.getClass().getMethod("isSilent");
            Object result = method.invoke(notification);
            if (result instanceof Boolean)
                return (Boolean) result;
        } catch (Throwable ignored) {
        }
        for (String field : new String[]{"mSilent", "silent"}) {
            try {
                return CakeReflection.getBooleanField(notification, field);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** suppressAlertingDueToGrouping() 是 @hide; 反射不到返回 null, 调用方等价计算. */
    private static Boolean reflectSuppressGrouping(Notification notification) {
        try {
            Method method = notification.getClass().getMethod("suppressAlertingDueToGrouping");
            Object result = method.invoke(notification);
            if (result instanceof Boolean)
                return (Boolean) result;
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 渠道查询结果: 重要性 + lookup 状态, 区分查不到渠道与反射失败. */
    private static final class ChannelLookup {
        final int importance;
        final String lookup;

        ChannelLookup(int importance, String lookup) {
            this.importance = importance;
            this.lookup = lookup;
        }
    }

    /**
     * 尽力拿渠道重要性, 拿不到返回 unknown 哨兵, 绝不抛异常.
     *
     * <p>v1 bug: PreferencesHelper.getNotificationChannel(pkg, uid, channelId, includeDeleted)
     * 第二参是 uid 不是 userId, v1 传了 userId, 查 uid=0 的渠道必然 null.
     * v2 传目标应用 uid; BinderService 的签名是
     * getNotificationChannel(callingPkg, targetPkg, userId, channelId), 单独匹配.
     *
     * <p>优先走 NMS 内部 PreferencesHelper (BinderService.this$0.mPreferencesHelper):
     * Binder 入口有 callingUid 权限检查, 推送代发时大概率被拒; 内部 helper 没有这层检查.
     * 死锁评估: 本方法在入队 before 回调里执行, 当前线程还没拿 NMS 的锁,
     * helper 内部至多短暂拿 mNotificationLock, 与原入队调用的锁顺序一致, 无反转.
     * 只对相关通知调用, 频率低. 一条路径返回 null/失败时继续试下一条,
     * 最终 lookup 区分 ok / null (查了没这个渠道) / failed (反射或权限失败).
     */
    private static ChannelLookup channelImportance(Object thisObject, String pkg, String opPkg,
                                                   int userId, int targetUid, String channelId) {
        if (thisObject == null || channelId == null || targetUid <= 0)
            return new ChannelLookup(NotificationDiagPolicy.IMPORTANCE_UNKNOWN,
                    NotificationDiagPolicy.CHANNEL_LOOKUP_SKIPPED);
        ChannelLookup best = null;
        // 路径 1: this$0 (NMS) -> mPreferencesHelper; 路径 2: thisObject 自身是 NMS
        // (enqueueNotificationInternal 兜底入口) -> mPreferencesHelper.
        for (Object base : new Object[]{outerOf(thisObject), thisObject}) {
            if (base == null)
                continue;
            Object helper = null;
            try {
                helper = CakeReflection.getObjectField(base, "mPreferencesHelper");
            } catch (Throwable ignored) {
            }
            ChannelLookup result = invokeGetChannelImportance(
                    helper, pkg, opPkg, userId, targetUid, channelId);
            if (NotificationDiagPolicy.CHANNEL_LOOKUP_OK.equals(result.lookup))
                return result;
            best = preferLookup(best, result);
        }
        // 路径 3: Binder 入口自带的 getNotificationChannel (可能被权限检查拒绝).
        ChannelLookup result = invokeGetChannelImportance(
                thisObject, pkg, opPkg, userId, targetUid, channelId);
        if (NotificationDiagPolicy.CHANNEL_LOOKUP_OK.equals(result.lookup))
            return result;
        return preferLookup(best, result);
    }

    /** null 比 failed 更有信息量 (至少反射通了), 优先保留. */
    private static ChannelLookup preferLookup(ChannelLookup current, ChannelLookup candidate) {
        if (candidate == null)
            return current;
        if (current == null)
            return candidate;
        if (NotificationDiagPolicy.CHANNEL_LOOKUP_NULL.equals(candidate.lookup)
                && !NotificationDiagPolicy.CHANNEL_LOOKUP_NULL.equals(current.lookup))
            return candidate;
        return current;
    }

    private static Object outerOf(Object thisObject) {
        try {
            return CakeReflection.getObjectField(thisObject, "this$0");
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 在 target 上按签名形状找 getNotificationChannel 并调用, 沿父类链找
     * (getDeclaredMethods 只查声明类, 方法可能声明在父类).
     * 支持的形状:
     * <ul>
     *     <li>PreferencesHelper: (String pkg, int uid, String channelId, boolean)</li>
     *     <li>旧 helper: (String pkg, int uid, String channelId)</li>
     *     <li>BinderService: (String callingPkg, String targetPkg, int userId, String channelId)</li>
     *     <li>INotificationManager 旧式: (String pkg, String channelId)</li>
     * </ul>
     */
    private static ChannelLookup invokeGetChannelImportance(Object target, String pkg,
                                                            String opPkg, int userId,
                                                            int targetUid, String channelId) {
        if (target == null)
            return new ChannelLookup(NotificationDiagPolicy.IMPORTANCE_UNKNOWN,
                    NotificationDiagPolicy.CHANNEL_LOOKUP_FAILED);
        boolean sawNull = false;
        for (Class<?> clazz = target.getClass(); clazz != null && clazz != Object.class;
             clazz = clazz.getSuperclass()) {
            Method[] methods;
            try {
                methods = clazz.getDeclaredMethods();
            } catch (Throwable ignored) {
                continue;
            }
            for (Method method : methods) {
                if (!method.getName().equals("getNotificationChannel"))
                    continue;
                Class<?>[] params = method.getParameterTypes();
                Object[] invokeArgs = null;
                if (params.length == 4 && params[0] == String.class && params[1] == int.class
                        && params[2] == String.class && params[3] == boolean.class)
                    invokeArgs = new Object[]{pkg, targetUid, channelId, false};
                else if (params.length == 4 && params[0] == String.class
                        && params[1] == String.class && params[2] == int.class
                        && params[3] == String.class)
                    invokeArgs = new Object[]{
                            opPkg == null || opPkg.isEmpty() ? pkg : opPkg, pkg, userId, channelId};
                else if (params.length == 3 && params[0] == String.class
                        && params[1] == int.class && params[2] == String.class)
                    invokeArgs = new Object[]{pkg, targetUid, channelId};
                else if (params.length == 2 && params[0] == String.class
                        && params[1] == String.class)
                    invokeArgs = new Object[]{pkg, channelId};
                if (invokeArgs == null)
                    continue;
                try {
                    method.setAccessible(true);
                    Object channel = method.invoke(target, invokeArgs);
                    if (channel instanceof NotificationChannel)
                        return new ChannelLookup(
                                ((NotificationChannel) channel).getImportance(),
                                NotificationDiagPolicy.CHANNEL_LOOKUP_OK);
                    if (channel == null)
                        sawNull = true;
                } catch (Throwable ignored) {
                    // 权限拒绝/反射失败: 继续试其它形状与路径.
                }
            }
        }
        return new ChannelLookup(NotificationDiagPolicy.IMPORTANCE_UNKNOWN,
                sawNull ? NotificationDiagPolicy.CHANNEL_LOOKUP_NULL
                        : NotificationDiagPolicy.CHANNEL_LOOKUP_FAILED);
    }

    // ------------------------------------------------------------ 勿扰/屏幕状态

    /**
     * 勿扰模式值 (Settings.Global.ZEN_MODE_*: 0=关, 1=重要优先, 2=完全静音, 3=仅闹钟).
     * 反射 NMS 的 mZenModeHelper.getZenMode(), 拿不到返回 "unknown".
     */
    private static String zenMode(Object thisObject) {
        for (Object base : new Object[]{outerOf(thisObject), thisObject}) {
            if (base == null)
                continue;
            try {
                Object helper = CakeReflection.getObjectField(base, "mZenModeHelper");
                if (helper == null)
                    continue;
                for (Class<?> clazz = helper.getClass();
                     clazz != null && clazz != Object.class; clazz = clazz.getSuperclass()) {
                    try {
                        Method method = clazz.getDeclaredMethod("getZenMode");
                        method.setAccessible(true);
                        Object result = method.invoke(helper);
                        if (result instanceof Number)
                            return String.valueOf(((Number) result).intValue());
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return "unknown";
    }

    private static String boolOrUnknown(Boolean value) {
        return value == null ? "unknown" : value.toString();
    }

    /** 屏幕是否亮屏可交互; 拿不到 context 返回 null. */
    private static Boolean screenInteractive() {
        try {
            Context context = ActivityManagerService.getContext();
            if (context == null)
                return null;
            PowerManager powerManager =
                    (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            return powerManager == null ? null : powerManager.isInteractive();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 锁屏是否锁定; 拿不到 context 返回 null. */
    private static Boolean keyguardLocked() {
        try {
            Context context = ActivityManagerService.getContext();
            if (context == null)
                return null;
            KeyguardManager keyguardManager =
                    (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
            return keyguardManager == null ? null : keyguardManager.isKeyguardLocked();
        } catch (Throwable ignored) {
            return null;
        }
    }
}
