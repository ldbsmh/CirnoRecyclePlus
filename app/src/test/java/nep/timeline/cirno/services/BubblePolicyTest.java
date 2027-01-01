package nep.timeline.cirno.services;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BubblePolicyTest {
    @Test
    public void notificationBubbleSignalIsBubble() {
        assertTrue(BubblePolicy.isBubbleSignal(true, false));
    }

    @Test
    public void organizedTaskSignalIsBubble() {
        // 通用应用气泡 launchedFromBubble 为 false, 靠 organizer 任务信号命中.
        assertTrue(BubblePolicy.isBubbleSignal(false, true));
    }

    @Test
    public void bothSignalsIsBubble() {
        assertTrue(BubblePolicy.isBubbleSignal(true, true));
    }

    @Test
    public void noSignalIsNotBubble() {
        assertFalse(BubblePolicy.isBubbleSignal(false, false));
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
}
