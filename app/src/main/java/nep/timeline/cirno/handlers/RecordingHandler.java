package nep.timeline.cirno.handlers;

import java.util.Set;

import nep.timeline.cirno.entity.AppRecord;
import nep.timeline.cirno.log.Log;
import nep.timeline.cirno.services.FreezerService;
import nep.timeline.cirno.threads.FreezerHandler;

public class RecordingHandler {
    public static final int RECORD_RIID_INVALID = -1;
    public static final int RECORDER_STATE_STARTED = 0;
    public static final int RECORDER_STATE_STOPPED = 1;
    private static final java.util.Map<Integer, AppRecord> RIID_OWNERS = new java.util.LinkedHashMap<Integer, AppRecord>(16, .75f, true) {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<Integer, AppRecord> eldest) { return size() > 512; }
    };

    public static void rememberOwner(int riid, AppRecord appRecord) {
        synchronized (RIID_OWNERS) { RIID_OWNERS.put(riid, appRecord); }
    }

    public static void releaseByRiid(int riid) {
        AppRecord owner;
        synchronized (RIID_OWNERS) { owner = RIID_OWNERS.remove(riid); }
        if (owner != null) call(owner, RECORDER_STATE_STOPPED, riid);
    }

    public static void call(AppRecord appRecord, int event, int riid) {
        Set<Integer> set = appRecord.getAppState().getRecodingIds();
        boolean active;
        synchronized (set) {
            if (event == RECORDER_STATE_STARTED) { set.add(riid); rememberOwner(riid, appRecord); }
            else { set.remove(riid); }
            active = !set.isEmpty();
        }
        if (!active) {
            if (appRecord.getAppState().setRecording(false)) {
                Log.d("应用 " + appRecord.getPackageNameWithUser() + " 停止录音");
                FreezerHandler.sendFreezeMessageIgnoreMessages(appRecord, 3000);
            }
        } else if (appRecord.getAppState().setRecording(true)) {
            Log.d("应用 " + appRecord.getPackageNameWithUser() + " 开始录音");
            FreezerService.thaw(appRecord);
        }
    }
}
