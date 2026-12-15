package nep.timeline.cirno.services;

import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BinderWakePolicyTest {
    private static final int FREE_BUFFER_FULL = 7;

    @After
    public void tearDown() {
        BinderWakePolicy.resetForTests();
    }

    @Test
    public void syncBinderIsHandled() {
        assertTrue(BinderWakePolicy.shouldHandleEvent(0, 1, FREE_BUFFER_FULL));
    }

    @Test
    public void ordinaryOnewayBinderIsIgnored() {
        assertFalse(BinderWakePolicy.shouldHandleEvent(1, 1, FREE_BUFFER_FULL));
    }

    @Test
    public void asyncFreeBufferFullIsHandled() {
        assertTrue(BinderWakePolicy.shouldHandleEvent(1, FREE_BUFFER_FULL, FREE_BUFFER_FULL));
    }

    @Test
    public void legacyOnewayOnlyHandlesFreeBufferFull() {
        assertFalse(BinderWakePolicy.shouldHandleLegacyEvent(1, "TRANSACTION"));
        assertTrue(BinderWakePolicy.shouldHandleLegacyEvent(1, "free_buffer_full"));
    }

    @Test
    public void frozenUidWakesImmediately() {
        assertTrue(BinderWakePolicy.shouldDispatch(10123, 1000L, true, 3000L));
    }

    @Test
    public void unfrozenUidOutsideWakeWindowIsIgnored() {
        assertFalse(BinderWakePolicy.shouldDispatch(10123, 1000L, false, 3000L));
    }

    @Test
    public void eventsInsideWakeWindowAreThrottled() {
        assertTrue(BinderWakePolicy.shouldDispatch(10123, 1000L, true, 3000L));
        assertFalse(BinderWakePolicy.shouldDispatch(10123, 1100L, false, 3000L));
        assertTrue(BinderWakePolicy.shouldDispatch(10123, 1300L, false, 3000L));
    }

    @Test
    public void frozenUidBypassesThrottleToAvoidMissedWake() {
        assertTrue(BinderWakePolicy.shouldDispatch(10123, 1000L, true, 3000L));
        assertTrue(BinderWakePolicy.shouldDispatch(10123, 1050L, true, 3000L));
    }

    @Test
    public void expiredWakeWindowDoesNotKeepUidAwake() {
        assertTrue(BinderWakePolicy.shouldDispatch(10123, 1000L, true, 3000L));
        assertFalse(BinderWakePolicy.shouldDispatch(10123, 4100L, false, 3000L));
    }
}
