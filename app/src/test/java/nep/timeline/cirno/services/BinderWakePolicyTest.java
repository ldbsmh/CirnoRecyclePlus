package nep.timeline.cirno.services;

import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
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
    public void frozenUidRetriesAreThrottledWhileKernelTransitionIsPending() {
        assertTrue(BinderWakePolicy.shouldDispatch(10123, 1000L, true, 3000L));
        assertFalse(BinderWakePolicy.shouldDispatch(10123, 1050L, true, 3000L));
        assertFalse(BinderWakePolicy.shouldDispatch(10123, 1249L, true, 3000L));
        assertTrue(BinderWakePolicy.shouldDispatch(10123, 1250L, true, 3000L));
    }

    @Test
    public void isolatedRuntimeUidResolvesToOwningApplicationUid() {
        assertEquals(10123, BinderWakePolicy.resolveApplicationUid(99002, 1234, 99002, 10123));
    }

    @Test
    public void ownerUidEventAlsoResolvesForIsolatedProcess() {
        assertEquals(10123, BinderWakePolicy.resolveApplicationUid(10123, 1234, 99002, 10123));
    }

    @Test
    public void staleOrReusedTargetPidIsRejected() {
        assertEquals(-1, BinderWakePolicy.resolveApplicationUid(99002, 1234, 99003, 10123));
        assertEquals(-1, BinderWakePolicy.resolveApplicationUid(99002, 1234, 99002, -1));
    }

    @Test
    public void legacyEventWithoutPidKeepsUid() {
        assertEquals(10123, BinderWakePolicy.resolveApplicationUid(10123, 0, -1, -1));
    }

    @Test
    public void expiredWakeWindowDoesNotKeepUidAwake() {
        assertTrue(BinderWakePolicy.shouldDispatch(10123, 1000L, true, 3000L));
        assertFalse(BinderWakePolicy.shouldDispatch(10123, 4100L, false, 3000L));
    }
}
