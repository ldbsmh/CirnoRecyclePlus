package nep.timeline.cirno.hooks.android.recorder;

import nep.timeline.cirno.framework.MethodHook;
import nep.timeline.cirno.handlers.RecordingHandler;
import nep.timeline.cirno.reflect.CakeHooker;

public class ReleaseRecorderHook extends MethodHook {
    public ReleaseRecorderHook(ClassLoader classLoader) {
        super(classLoader);
    }

    @Override
    public String getTargetClass() {
        return "com.android.server.audio.RecordingActivityMonitor";
    }

    @Override
    public String getTargetMethod() {
        return "releaseRecorder";
    }

    @Override
    public Object[] getTargetParam() {
        return new Object[] { int.class };
    }

    @Override
    public CakeHooker.Callback getTargetHook() {
        return new CakeHooker.Callback() {
            @Override
            public void call(CakeHooker.BeforeHookCallback callback) {
                int riid = (int) callback.getArgs()[0];

                if (riid == RecordingHandler.RECORD_RIID_INVALID)
                    return;

                RecordingHandler.releaseByRiid(riid);
            }
        };
    }
}
