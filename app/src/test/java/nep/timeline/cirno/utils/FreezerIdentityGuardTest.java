package nep.timeline.cirno.utils;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class FreezerIdentityGuardTest {
    @Test
    public void matchingStartTimeAllowsOperation() {
        assertEquals(FrozenRW.OperationResult.IDENTITY_MATCHED,
                FrozenRW.classifyIdentity(1234L, 1234L));
    }

    @Test
    public void reusedPidIsRejected() {
        assertEquals(FrozenRW.OperationResult.IDENTITY_MISMATCH,
                FrozenRW.classifyIdentity(1234L, 5678L));
    }

    @Test
    public void missingProcessIsNotTreatedAsSuccessfulWrite() {
        assertEquals(FrozenRW.OperationResult.PROCESS_GONE,
                FrozenRW.classifyIdentity(1234L, -1L));
    }

    @Test
    public void unavailableIdentityFailsClosed() {
        assertEquals(FrozenRW.OperationResult.IDENTITY_UNAVAILABLE,
                FrozenRW.classifyIdentity(-1L, 1234L));
    }
}
