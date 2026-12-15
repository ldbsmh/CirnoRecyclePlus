package nep.timeline.cirno.utils;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FreezerOperationStateTest {
    @Test
    public void onlyCurrentOperationCanBeConfirmed() {
        FreezerOperationState state = new FreezerOperationState();
        long freeze = state.begin(FreezerOperationState.FROZEN);
        long thaw = state.begin(FreezerOperationState.THAWED);

        assertFalse(state.confirm(freeze, FreezerOperationState.FROZEN));
        assertTrue(state.confirm(thaw, FreezerOperationState.THAWED));
        assertEquals(FreezerOperationState.THAWED, state.getConfirmedState());
        assertEquals(thaw, state.getConfirmedSequence());
    }

    @Test
    public void unconfirmedThawRemainsARequiredThaw() {
        FreezerOperationState state = new FreezerOperationState();
        long freeze = state.begin(FreezerOperationState.FROZEN);
        assertTrue(state.confirm(freeze, FreezerOperationState.FROZEN));
        long thaw = state.begin(FreezerOperationState.THAWED);

        assertTrue(state.needsThaw());
        assertTrue(state.verificationExhausted(thaw));
        assertTrue(state.needsThaw());
    }

    @Test
    public void confirmedThawClearsPendingThawRequirement() {
        FreezerOperationState state = new FreezerOperationState();
        long thaw = state.begin(FreezerOperationState.THAWED);

        assertTrue(state.needsThaw());
        assertTrue(state.confirm(thaw, FreezerOperationState.THAWED));
        assertFalse(state.needsThaw());
        assertFalse(state.isVerificationPending());
    }

    @Test
    public void failedThawPreservesLastConfirmedFrozenState() {
        FreezerOperationState state = new FreezerOperationState();
        long freeze = state.begin(FreezerOperationState.FROZEN);
        assertTrue(state.confirm(freeze, FreezerOperationState.FROZEN));
        long thaw = state.begin(FreezerOperationState.THAWED);

        assertTrue(state.writeFailed(thaw));
        assertTrue(state.needsThaw());
        assertEquals(FreezerOperationState.FROZEN, state.getConfirmedState());
    }

    @Test
    public void failedFreezeDoesNotBecomePendingThaw() {
        FreezerOperationState state = new FreezerOperationState();
        long freeze = state.begin(FreezerOperationState.FROZEN);
        assertTrue(state.writeFailed(freeze));
        assertFalse(state.needsThaw());
    }

    @Test
    public void processRemovalInvalidatesDelayedVerification() {
        FreezerOperationState state = new FreezerOperationState();
        long token = state.begin(FreezerOperationState.THAWED);
        state.invalidate();

        assertFalse(state.isCurrent(token));
        assertFalse(state.confirm(token, FreezerOperationState.THAWED));
        assertFalse(state.needsThaw());
        assertEquals(FreezerOperationState.UNKNOWN, state.getConfirmedState());
    }

    @Test
    public void freezeRequestDoesNotLookLikePendingThaw() {
        FreezerOperationState state = new FreezerOperationState();
        long token = state.begin(FreezerOperationState.FROZEN);
        assertFalse(state.needsThaw());
        assertTrue(state.confirm(token, FreezerOperationState.FROZEN));
        assertFalse(state.needsThaw());
    }

    @Test
    public void identicalPendingOperationCanBeCoalesced() {
        FreezerOperationState state = new FreezerOperationState();
        long first = state.begin(FreezerOperationState.THAWED);

        assertEquals(1, state.coalesceSamePendingOperation(FreezerOperationState.THAWED));
        assertEquals(0, state.coalesceSamePendingOperation(FreezerOperationState.FROZEN));
        assertEquals(first, state.getSequence());

        // Repeated same-direction requests must not allocate a new sequence.
        assertEquals(2, state.coalesceSamePendingOperation(FreezerOperationState.THAWED));
        assertEquals(first, state.getSequence());
    }

    @Test
    public void oppositeOperationIsNotCoalesced() {
        FreezerOperationState state = new FreezerOperationState();
        state.begin(FreezerOperationState.THAWED);

        assertEquals(0, state.coalesceSamePendingOperation(FreezerOperationState.FROZEN));
        long freeze = state.begin(FreezerOperationState.FROZEN);
        assertEquals(1, state.coalesceSamePendingOperation(FreezerOperationState.FROZEN));
        assertEquals(0, state.coalesceSamePendingOperation(FreezerOperationState.THAWED));
        assertEquals(freeze, state.getSequence());
    }

    @Test
    public void exhaustedVerificationCanBeRetried() {
        FreezerOperationState state = new FreezerOperationState();
        long thaw = state.begin(FreezerOperationState.THAWED);
        assertTrue(state.verificationExhausted(thaw));
        assertEquals(0, state.coalesceSamePendingOperation(FreezerOperationState.THAWED));

        long retry = state.begin(FreezerOperationState.THAWED);
        assertTrue(retry > thaw);
        assertEquals(1, state.coalesceSamePendingOperation(FreezerOperationState.THAWED));
    }

}
