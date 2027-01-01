package nep.timeline.cirno.services;

import com.google.gson.Gson;

import org.junit.Test;

import nep.timeline.cirno.configs.settings.GlobalSettings;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BubblePolicyTest {
    @Test
    public void notificationBubbleSignalIsBubble() {
        assertTrue(BubblePolicy.isBubbleSignal(true, false, false));
    }

    @Test
    public void createdByOrganizerSignalIsBubble() {
        // 通用应用气泡 launchedFromBubble 为 false, 靠 organizer 创建任务信号命中.
        assertTrue(BubblePolicy.isBubbleSignal(false, true, true));
    }

    @Test
    public void bothSignalsIsBubble() {
        assertTrue(BubblePolicy.isBubbleSignal(true, true, true));
    }

    @Test
    public void noSignalIsNotBubble() {
        assertFalse(BubblePolicy.isBubbleSignal(false, false, false));
    }

    @Test
    public void organizedAloneIsNotBubble() {
        // 回归用例 (2027-01-01 真机误判): Shell organizer 接管普通 root task,
        // 正常全屏应用 isOrganized 为 true, 不能据此登记为气泡.
        assertFalse(BubblePolicy.isBubbleSignal(false, false, true));
    }

    @Test
    public void protectedOnlyWhenBubbleAndSwitchOn() {
        assertTrue(BubblePolicy.isProtected(true, true));
        assertFalse(BubblePolicy.isProtected(true, false));
        assertFalse(BubblePolicy.isProtected(false, true));
        assertFalse(BubblePolicy.isProtected(false, false));
    }

    @Test
    public void stoppedWithBubbleDoesNotScheduleFreeze() {
        // 气泡收起贴边 = stopped: 气泡还在就不安排冻结.
        assertFalse(BubblePolicy.shouldScheduleFreezeOnStopped(true, true));
    }

    @Test
    public void stoppedWithoutBubbleSchedulesFreeze() {
        assertTrue(BubblePolicy.shouldScheduleFreezeOnStopped(false, true));
    }

    @Test
    public void switchOffRestoresOldBehavior() {
        assertTrue(BubblePolicy.shouldScheduleFreezeOnStopped(true, false));
    }

    @Test
    public void bubbleNoFreezeDefaultsOffUntilManuallyEnabled() {
        // 默认关: 新装 / 旧配置文件没有这个字段时都不豁免, 必须用户手动开启.
        assertFalse(new GlobalSettings().keepBubbleAppsUnfrozen);
        assertFalse(new Gson().fromJson("{}", GlobalSettings.class).keepBubbleAppsUnfrozen);
        // 用户手动开启后写进配置的 true 正常保留.
        assertTrue(new Gson().fromJson("{\"keepBubbleAppsUnfrozen\":true}",
                GlobalSettings.class).keepBubbleAppsUnfrozen);
    }
}
