package nep.timeline.cirno.hooks.android.activity;

import android.app.usage.UsageEvents;
import android.os.IBinder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import nep.timeline.cirno.GlobalVars;
import nep.timeline.cirno.configs.settings.GlobalSettings;
import nep.timeline.cirno.reflect.CakeHooker;
import nep.timeline.cirno.virtuals.ActivityRecord;
import nep.timeline.cirno.entity.AppRecord;
import nep.timeline.cirno.framework.MethodHook;
import nep.timeline.cirno.log.Log;
import nep.timeline.cirno.services.BubblePolicy;
import nep.timeline.cirno.services.FreezerService;
import nep.timeline.cirno.threads.FreezerHandler;

public class ActivityStatsHook extends MethodHook {
    private static final Map<IBinder, ActivityRecord> activityRecords = new ConcurrentHashMap<>();
    private static final List<Integer> events = List.of(UsageEvents.Event.ACTIVITY_RESUMED, UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED, UsageEvents.Event.ACTIVITY_STOPPED + 1);
    /** 反射方法缓存 (含负缓存): 本 hook 在 WMS 锁栈里跑, 不能每次事件都重新找方法. */
    private static final Map<String, Optional<Method>> METHOD_CACHE = new ConcurrentHashMap<>();

    public ActivityStatsHook(ClassLoader classLoader) {
        super(classLoader);
    }

    @Override
    public String getTargetClass() {
        return "com.android.server.wm.ActivityTaskManagerService";
    }

    @Override
    public String getTargetMethod() {
        return "updateActivityUsageStats";
    }

    @Override
    public Object[] getTargetParam() {
        return new Object[] { "com.android.server.wm.ActivityRecord", int.class };
    }

    @Override
    public CakeHooker.Callback getTargetHook() {
        return new CakeHooker.Callback() {
            @Override
            public void call(CakeHooker.BeforeHookCallback callback) {
                int event = (int) callback.getArgs()[1];

                if (!events.contains(event))
                    return;

                Object activityObject = callback.getArgs()[0];
                if (activityObject == null)
                    return;

                ActivityRecord record = new ActivityRecord(activityObject);

                ActivityRecord activityRecord = activityRecords.computeIfAbsent(record.getToken(), k -> record);
                if (activityRecord == null)
                    return;

                AppRecord appRecord = activityRecord.toAppRecord();
                if (appRecord == null)
                    return;

                boolean destroyed = event == UsageEvents.Event.ACTIVITY_STOPPED + 1;
                // 气泡信号评估必须在改 visible 之前: stopped 正是气泡收起贴边的时刻,
                // 要先登记气泡状态, 下面才知道该不该安排冻结. destroyed 时信号可能已失效,
                // 只做清除, 不再评估.
                if (!destroyed)
                    updateBubbleState(appRecord, activityObject, activityRecord.getToken());

                if (event == UsageEvents.Event.ACTIVITY_RESUMED) {
                    appRecord.getAppState().getActivities().add(activityRecord.getToken());
                    if (appRecord.getAppState().setVisible(true)) {
                        Log.d(appRecord.getPackageNameWithUser() + " 进入前台");
                        // updateActivityUsageStats 在 ActivityRecord.setState 的 WMS 锁栈中调用；
                        // 这里只能用无锁快速解冻，避免与 FreezerService.LOCK 形成反向等待。
                        FreezerService.temporaryUnfreezeFast(appRecord, "进入前台", 10_000L);
                    }
                    return;
                }

                if (event == UsageEvents.Event.ACTIVITY_PAUSED) {
                    // 暂停不等于进入后台: 文件选择器、权限弹窗、Chooser、分屏等场景下
                    // Activity 仍是可见的. 这里绝不能把 activity 从可见集合移除,
                    // 否则调用方 3 秒后会被冻结, 返回结果时无法恢复.
                    appRecord.getAppState().getActivities().add(activityRecord.getToken());
                    appRecord.getAppState().setVisible(true);
                    return;
                }

                // ACTIVITY_STOPPED / ACTIVITY_DESTROYED 才是真正不可见.
                appRecord.getAppState().getActivities().remove(activityRecord.getToken());
                if (destroyed) {
                    activityRecords.remove(record.getToken());
                    // 气泡被划掉: 清除气泡登记. 若这是最后一个气泡且应用已不可见,
                    // 恢复正常冻结调度 (气泡存在期间一直没安排过).
                    if (appRecord.getAppState().removeBubbleToken(activityRecord.getToken())) {
                        Log.i(appRecord.getPackageNameWithUser() + " 气泡小窗已消失, 恢复冻结调度");
                        if (appRecord.getAppState().getActivities().isEmpty()
                                && !appRecord.getAppState().isVisible())
                            FreezerHandler.sendFreezeMessage(appRecord, 5000);
                    }
                }

                if (appRecord.getAppState().getActivities().isEmpty()) {
                    if (appRecord.getAppState().setVisible(false)) {
                        Log.d(appRecord.getPackageNameWithUser() + " 进入后台");
                        // 气泡收起贴边也会走到这里 (stopped): 气泡还在就不安排冻结,
                        // 等气泡划掉时由 destroyed 路径安排. 开关关闭时照旧安排.
                        if (BubblePolicy.shouldScheduleFreezeOnStopped(
                                appRecord.getAppState().isBubble(), keepBubbleAppsUnfrozen()))
                            FreezerHandler.sendFreezeMessage(appRecord, 5000);
                    }
                }
            }
        };
    }

    private static boolean keepBubbleAppsUnfrozen() {
        // 默认关闭: 配置还没加载完成时按关处理, 与 GlobalSettings 字段默认值一致,
        // 只有用户手动开启后才豁免气泡应用.
        GlobalSettings globalSettings = GlobalVars.globalSettings;
        return globalSettings != null && globalSettings.keepBubbleAppsUnfrozen;
    }

    /**
     * 评估气泡信号并更新 AppState 的气泡登记, 状态翻转时打一行判别日志.
     *
     * <p>信号: {@code getLaunchedFromBubble()} (通知气泡) 或所在 Task 由 organizer
     * 创建 {@code isCreatedByOrganizer()} (应用气泡的 TaskView 任务).
     * {@code isOrganized()} 与 windowingMode 只进日志不参与判定: Shell organizer
     * 接管普通 root task, 全屏应用 isOrganized 也为 true, 拿它判定会误登记.
     * 全部反射安全降级: 方法/字段缺失或抛异常一律按 false / -1 处理,
     * 绝不在 WMS 锁栈里抛异常.
     */
    private static void updateBubbleState(AppRecord appRecord, Object activityObject, IBinder token) {
        try {
            boolean launchedFromBubble = callBoolean(activityObject, "getLaunchedFromBubble")
                    || getBooleanField(activityObject, "mLaunchedFromBubble");
            Object task = callObject(activityObject, "getTask");
            if (task == null)
                task = getObjectField(activityObject, "task");
            boolean createdByOrganizer = task != null
                    && callBoolean(task, "isCreatedByOrganizer");
            // organized 只进日志对照, 不参与判定 (普通全屏应用也为 true).
            boolean organized = task != null && callBoolean(task, "isOrganized");

            if (BubblePolicy.isBubbleSignal(launchedFromBubble, createdByOrganizer, organized)) {
                if (appRecord.getAppState().addBubbleToken(token)) {
                    int windowingMode = callInt(activityObject, "getWindowingMode", -1);
                    if (windowingMode < 0 && task != null)
                        windowingMode = callInt(task, "getWindowingMode", -1);
                    Log.i(appRecord.getPackageNameWithUser() + " 气泡小窗出现, 不冻结"
                            + " launchedFromBubble=" + launchedFromBubble
                            + " createdByOrganizer=" + createdByOrganizer
                            + " organized=" + organized
                            + " windowingMode=" + windowingMode);
                    // 气泡出现前可能已被冻结 (如先冻后开气泡): 无锁快速解冻, 同进入前台路径.
                    FreezerService.temporaryUnfreezeFast(appRecord, "气泡小窗", 10_000L);
                }
            } else if (appRecord.getAppState().removeBubbleToken(token)) {
                // Activity 已移出气泡任务 (如气泡展开为全屏): 清除登记,
                // 后续 stopped 时按普通后台应用安排冻结.
                Log.i(appRecord.getPackageNameWithUser() + " 已移出气泡小窗");
            }
        } catch (Throwable ignored) {
            // 气泡判定失败只影响豁免, 不能影响 WMS 本身的事件处理.
        }
    }

    private static Method cachedMethod(Class<?> clazz, String name) {
        String key = clazz.getName() + '#' + name;
        Optional<Method> cached = METHOD_CACHE.get(key);
        if (cached != null)
            return cached.orElse(null);
        Method method = null;
        try {
            method = clazz.getMethod(name);
            method.setAccessible(true);
        } catch (Throwable ignored) {
            // 负缓存: ROM 上没有这个方法就别每次事件都重试.
        }
        METHOD_CACHE.put(key, Optional.ofNullable(method));
        return method;
    }

    private static Object callObject(Object target, String methodName) {
        if (target == null)
            return null;
        try {
            Method method = cachedMethod(target.getClass(), methodName);
            return method == null ? null : method.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean callBoolean(Object target, String methodName) {
        Object value = callObject(target, methodName);
        return value instanceof Boolean && (Boolean) value;
    }

    private static int callInt(Object target, String methodName, int fallback) {
        Object value = callObject(target, methodName);
        return value instanceof Number ? ((Number) value).intValue() : fallback;
    }

    private static Object getObjectField(Object target, String fieldName) {
        if (target == null)
            return null;
        try {
            Class<?> clazz = target.getClass();
            while (clazz != null) {
                try {
                    Field field = clazz.getDeclaredField(fieldName);
                    field.setAccessible(true);
                    return field.get(target);
                } catch (NoSuchFieldException e) {
                    clazz = clazz.getSuperclass();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean getBooleanField(Object target, String fieldName) {
        Object value = getObjectField(target, fieldName);
        return value instanceof Boolean && (Boolean) value;
    }

    /**
     * 返回结果 / 启动 Activity 前按 token 解冻调用方.
     *
     * <p>调用方在 startActivityForResult 后会先 PAUSED 再 STOPPED; 如果用户在选择器里
     * 停留超过冻结延迟, 调用方已经被冻住. 系统把结果送回前必须先解冻, 否则结果投递
     * 事务会排在冻结进程后面, 文件管理器看起来一直卡住.
     */
    public static void thawForToken(IBinder token, String reason) {
        if (token == null)
            return;
        ActivityRecord activityRecord = activityRecords.get(token);
        if (activityRecord == null)
            return;
        AppRecord appRecord = activityRecord.toAppRecord();
        if (appRecord != null)
            FreezerService.temporaryUnfreezeIfNeed(appRecord, reason, 10_000);
    }
}
