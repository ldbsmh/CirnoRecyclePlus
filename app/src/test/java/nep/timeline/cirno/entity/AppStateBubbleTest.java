package nep.timeline.cirno.entity;

import android.os.IBinder;

import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AppStateBubbleTest {
    private static final AtomicInteger NEXT_ID = new AtomicInteger();

    /** 假 IBinder token: 只需要 identity 语义的 equals/hashCode. */
    private static IBinder fakeToken() {
        int id = NEXT_ID.incrementAndGet();
        return (IBinder) Proxy.newProxyInstance(
                AppStateBubbleTest.class.getClassLoader(),
                new Class<?>[]{IBinder.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hashCode" -> id;
                    case "equals" -> proxy == args[0];
                    case "toString" -> "fakeToken-" + id;
                    default -> null;
                });
    }

    @Test
    public void addTokenFlipsBubbleOnOnce() {
        AppState state = new AppState(null);
        IBinder token = fakeToken();
        assertFalse(state.isBubble());
        assertTrue(state.addBubbleToken(token));
        assertTrue(state.isBubble());
        // 重复登记同一 token 不再翻转.
        assertFalse(state.addBubbleToken(token));
        assertTrue(state.isBubble());
    }

    @Test
    public void multipleTokensKeepBubbleUntilLastRemoved() {
        AppState state = new AppState(null);
        IBinder first = fakeToken();
        IBinder second = fakeToken();
        assertTrue(state.addBubbleToken(first));
        assertFalse(state.addBubbleToken(second));
        // 移除一个还有另一个气泡: 不翻转, 仍受保护.
        assertFalse(state.removeBubbleToken(first));
        assertTrue(state.isBubble());
        assertTrue(state.removeBubbleToken(second));
        assertFalse(state.isBubble());
    }

    @Test
    public void removeUnknownOrNullTokenIsNoOp() {
        AppState state = new AppState(null);
        assertFalse(state.removeBubbleToken(fakeToken()));
        assertFalse(state.removeBubbleToken(null));
        assertFalse(state.addBubbleToken(null));
        assertFalse(state.isBubble());
    }

    @Test
    public void bubbleCanBeRegisteredAgainAfterRemoval() {
        AppState state = new AppState(null);
        IBinder token = fakeToken();
        assertTrue(state.addBubbleToken(token));
        assertTrue(state.removeBubbleToken(token));
        assertTrue(state.addBubbleToken(token));
        assertTrue(state.isBubble());
    }
}
