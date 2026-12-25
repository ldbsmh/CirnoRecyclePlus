package nep.timeline.cirno.hooks.android.activity;

import java.lang.reflect.Method;

import nep.timeline.cirno.entity.AppRecord;
import nep.timeline.cirno.log.Log;
import nep.timeline.cirno.reflect.CakeHooker;
import nep.timeline.cirno.reflect.CakeReflection;
import nep.timeline.cirno.services.FreezerService;
import nep.timeline.cirno.virtuals.ActivityRecord;

/**
 * 「恢复已有任务」前解冻 (主修路径).
 *
 * <p>为什么需要这个 hook: 冻结中的进程无法响应 resume 事务. 用户从最近任务 / 返回手势 /
 * 应用切回一个被冻结的应用时, 系统侧先把任务提到前台, 发出 resume 事务, 然后一直等这个应用
 * 「绘制完成」才把画面切过去 —— 进程冻着就永远等不到, 表现就是「切回去画面卡死」, 最后多半
 * 以 ANR / 黑屏收场.
 *
 * <p>现有的几个解冻点都覆盖不到这条路径:
 * <ul>
 *     <li>{@link ActivityLaunchThawHook} 只匹配带 Intent 参数的 {@code startActivity*},
 *         而 {@code startActivityFromRecents(int taskId, ...)} 没有 Intent;</li>
 *     <li>「恢复已有任务」根本不走 startActivity;</li>
 *     <li>{@link ActivityStatsHook} 的 ACTIVITY_RESUMED 是应用真正 resume 之后才上报的, 太晚.</li>
 * </ul>
 *
 * <p>这里改 hook {@code ActivityRecord.setState}: 系统在发出 resume 事务**之前**会先把
 * ActivityRecord 置为 RESUMING, 这个点在 system_server 里, 与目标进程是否冻结无关, 因此
 * 一定能触发. A12 的入参是 InstanceState (字符串), A13+ 是 State 枚举, 统一按 toString 判断.
 */
public class ActivityResumeThawHook {
    private static final String TARGET_CLASS = "com.android.server.wm.ActivityRecord";
    private static final String TARGET_METHOD = "setState";

    /** 解冻后保持多久不再冻结: 和「启动 Activity」保持一致, 给应用留出绘制时间. */
    private static final long RESUME_WAKE_HOLD_MS = 10_000L;

    public ActivityResumeThawHook(ClassLoader classLoader) {
        install(classLoader);
    }

    private static void install(ClassLoader classLoader) {
        try {
            Class<?> clazz = CakeReflection.findClassIfExists(TARGET_CLASS, classLoader);
            if (clazz == null) {
                Log.w("找不到 " + TARGET_CLASS + ", 恢复任务前解冻 Hook 未安装");
                return;
            }

            int count = 0;
            for (Method method : clazz.getDeclaredMethods()) {
                if (!TARGET_METHOD.equals(method.getName()))
                    continue;
                // setState 有多个重载 (A12: setState(InstanceState, String);
                // A13+: setState(State, String); 还有些版本多两个 long 参数), 全部挂上,
                // 用第一个参数的状态名过滤, 不需要知道具体类型.
                if (method.getParameterTypes().length < 1)
                    continue;
                CakeHooker.hookBefore(method, callback ->
                        handleState(callback.getArgs(), callback.getThisObject()));
                count++;
            }

            if (count == 0)
                Log.w("ActivityRecord 上没找到任何 setState 重载, 恢复任务前解冻不可用");
            else
                Log.i("Activity 恢复前解冻 Hook: " + count + " 个 setState 重载");
        } catch (Throwable throwable) {
            Log.e("安装 Activity 恢复前解冻 Hook 失败", throwable);
        }
    }

    private static void handleState(Object[] args, Object recordInstance) {
        try {
            if (args == null || args.length == 0 || recordInstance == null)
                return;

            String state = stateName(args[0]);
            if (!isResumeState(state))
                return;

            ActivityRecord activityRecord = new ActivityRecord(recordInstance);
            AppRecord appRecord = activityRecord.toAppRecord();
            if (appRecord == null)
                return;

            // 只有真的冻着才走解冻流程: setState 调用很频繁, 不能每次都在冻结锁里走一圈.
            if (!appRecord.isFrozen() && !FreezerService.hasFrozenProcess(appRecord))
                return;

            // 这里跑在 WindowManagerGlobalLock 里: 只能用「无锁快速解冻」, 不能去抢
            // FreezerService.LOCK 做 cgroup I/O / 记账, 否则会和 AMS 侧线程形成 ABBA 死锁.
            FreezerService.temporaryUnfreezeFast(appRecord, "恢复任务(" + state + ")", RESUME_WAKE_HOLD_MS);
        } catch (Throwable ignored) {
            // 绝对不能把异常抛回 system_server.
        }
    }

    /** 状态对象转字符串: A12 是 InstanceState (toString 就是 "RESUMED"), A13+ 是枚举. */
    private static String stateName(Object state) {
        if (state == null)
            return "";
        try {
            return String.valueOf(state);
        } catch (Throwable throwable) {
            return "";
        }
    }

    /** 只关心 RESUMING / RESUMED, 两者都包含 "RESUM". */
    private static boolean isResumeState(String state) {
        // 只认明确的接收/校验状态；单看 RESUM 会把 PAUSED/STOPPED 当解冻时机。
        return state != null && (state.contains("RESUMING") || state.contains("RESUMED"));
    }
}
