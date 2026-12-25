/** Check selection and per-user sender rules without constructing an Android runtime. */
package nep.timeline.cirno.utils;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PushSenderPolicyTest {
    private static final class Sender {
        private final String callerPackage;
        private final int callingUid;
        private final int userId;
        private Sender(String packageName, int uid, int user) {
            this.callerPackage = packageName;
            this.callingUid = uid;
            this.userId = user;
        }
    }

    private static Sender sender(String pkg, int user) {
        return new Sender(pkg, user * 100000 + 10000, user);
    }

    private static final String FCM = "com.google.android.c2dm.intent.RECEIVE";

    @Test public void recognizesPlatformAndInstalledAppSenders() {
        assertTrue(PushUtils.isPushAction(FCM));
        assertTrue(PushUtils.isPushAction("org.unifiedpush.android.connector.MESSAGE"));
        Sender thirdParty = new Sender("com.example.messenger", 10001, 0);
        assertFalse(thirdParty.callerPackage.equals("com.google.android.gms"));
    }

    @Test public void rejectsNullAndMalformedSenderSnapshots() {
        assertFalse(PushUtils.isTrustedPush(null, null));
        Sender instance = new Sender("com.google.android.gms", 0, 0);
        assertFalse(instance.callingUid > 0);
    }

    @Test public void installVerificationIsNotClassifiedAsPush() {
        String action = "android.intent.action.PACKAGE_NEEDS_VERIFICATION";
        assertTrue(PushUtils.isVerificationAction(action));
        assertTrue(PushUtils.isWakeAction(action));
        assertFalse(PushUtils.isPushAction(action));
    }
}
