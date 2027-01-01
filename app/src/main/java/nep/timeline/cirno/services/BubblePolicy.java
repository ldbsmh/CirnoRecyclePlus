package nep.timeline.cirno.services;

/**
 * 气泡小窗信号的纯判定逻辑 (无 Android 依赖, 可单测).
 *
 * <p>两条信号任一命中即视为气泡任务:
 * <ul>
 *     <li>{@code launchedFromBubble}: ActivityRecord.getLaunchedFromBubble(),
 *         通知气泡启动的 Activity 为 true, 通用应用气泡为 false;</li>
 *     <li>{@code createdByOrganizer}: Activity 所在 Task 由 organizer 创建
 *         (Task.isCreatedByOrganizer), 气泡的 TaskView 任务走这条.
 *         副作用: 其它 organizer 创建的小窗 (自由窗口等) 也会被豁免, 这类窗口同样是
 *         用户主动留下的小窗, 一并保护是可接受的取舍, 判别日志会标明命中来源.</li>
 * </ul>
 *
 * <p>{@code organized} (Task.isOrganized) 明确不参与判定, 只进判别日志对照:
 * Shell TaskOrganizer 接管普通 root task, 正常全屏应用 isOrganized 也为 true.
 * 2027-01-01 真机实证: 用它判定会把开启开关后打开过的普通应用全部误登记为气泡.</p>
 *
 * <p>windowingMode 只进判别日志、不参与判定: 自由窗口模式不等于气泡,
 * 拿它当信号会把所有自由窗口应用都豁免, 范围过大.
 */
public final class BubblePolicy {
    private BubblePolicy() {
    }

    /**
     * 两条气泡信号任一命中即为气泡任务.
     *
     * @param organized Task.isOrganized, 只作日志对照, 不参与判定 (见类注释)
     */
    public static boolean isBubbleSignal(boolean launchedFromBubble,
                                         boolean createdByOrganizer,
                                         boolean organized) {
        return launchedFromBubble || createdByOrganizer;
    }

    /** 有气泡且全局开关开启时才受保护; 开关关闭时与旧行为完全一致. */
    public static boolean isProtected(boolean hasBubble, boolean keepBubbleAppsUnfrozen) {
        return hasBubble && keepBubbleAppsUnfrozen;
    }

    /**
     * Activity stopped 且活动集合已空时, 是否还要安排延迟冻结.
     *
     * <p>气泡收起贴边正是 stopped 的时刻: 气泡还在且开关开启时不安排,
     * 等气泡被划掉 (destroyed 清除气泡状态) 后再由那条路径安排.
     */
    public static boolean shouldScheduleFreezeOnStopped(boolean hasBubble,
                                                        boolean keepBubbleAppsUnfrozen) {
        return !isProtected(hasBubble, keepBubbleAppsUnfrozen);
    }
}
