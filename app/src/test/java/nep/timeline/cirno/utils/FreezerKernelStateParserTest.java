package nep.timeline.cirno.utils;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class FreezerKernelStateParserTest {
    @Test
    public void parsesFrozenState() {
        assertEquals(Boolean.TRUE, FrozenRW.parseKernelFrozenState(
                Arrays.asList("populated 1", "frozen 1")));
    }

    @Test
    public void parsesThawedState() {
        assertEquals(Boolean.FALSE, FrozenRW.parseKernelFrozenState(
                Arrays.asList("populated 1", "frozen 0")));
    }

    @Test
    public void missingFieldIsUnknown() {
        assertNull(FrozenRW.parseKernelFrozenState(Collections.singletonList("populated 1")));
    }

    @Test
    public void malformedFieldIsUnknown() {
        assertNull(FrozenRW.parseKernelFrozenState(
                Arrays.asList("frozen maybe", "populated 1")));
    }

    @Test
    public void nullInputIsUnknown() {
        assertNull(FrozenRW.parseKernelFrozenState(null));
    }
}
