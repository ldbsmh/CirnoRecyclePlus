package nep.timeline.cirno.utils;

import android.os.Process;

import java.nio.file.Files;
import java.nio.file.Paths;

import nep.timeline.cirno.log.Log;
import nep.timeline.cirno.virtuals.ProcessRecord;

public class FrozenRW {
    public enum OperationResult {
        IDENTITY_MATCHED,
        WRITE_ACCEPTED,
        PROCESS_GONE,
        IDENTITY_UNAVAILABLE,
        IDENTITY_MISMATCH,
        WRITE_FAILED
    }

    public static final String cgroupV2 = "/sys/fs/cgroup";
    private static final boolean cgroupV2SysAppIsolated;

    static {
        String path = "/sys/fs/cgroup/uid_1000/cgroup.freeze";
        cgroupV2SysAppIsolated = !Files.exists(Paths.get(path));
    }

    private static boolean writeFrozen(int uid, int pid, int frozenState) {
        if (!cgroupV2SysAppIsolated)
            return RWUtils.writeFrozen(cgroupV2 + "/uid_" + uid + "/pid_" + pid + "/cgroup.freeze", frozenState);

        if (uid < Process.FIRST_APPLICATION_UID)
            return RWUtils.writeFrozen(cgroupV2 + "/system/uid_" + uid + "/pid_" + pid + "/cgroup.freeze", frozenState);
        return RWUtils.writeFrozen(cgroupV2 + "/apps/uid_" + uid + "/pid_" + pid + "/cgroup.freeze", frozenState);
    }


    /** 纯身份判定逻辑，便于 JVM 回归测试。 */
    public static OperationResult classifyIdentity(long expectedStart, long actualStart) {
        if (expectedStart <= 0L)
            return OperationResult.IDENTITY_UNAVAILABLE;
        if (actualStart <= 0L)
            return OperationResult.PROCESS_GONE;
        if (expectedStart != actualStart)
            return OperationResult.IDENTITY_MISMATCH;
        return OperationResult.IDENTITY_MATCHED;
    }

    /**
     * 对已有 ProcessRecord 执行带生命周期校验的解冻。
     * WRITE_ACCEPTED 仅表示 cgroup 写入未报告错误，不代表内核已完成异步状态切换。
     */
    public static OperationResult thaw(ProcessRecord processRecord) {
        return writeForRecord(processRecord, 0);
    }

    /** 对已有 ProcessRecord 执行带生命周期校验的冻结。 */
    public static OperationResult freeze(ProcessRecord processRecord) {
        return writeForRecord(processRecord, 1);
    }

    private static OperationResult writeForRecord(ProcessRecord record, int state) {
        if (record == null)
            return OperationResult.PROCESS_GONE;
        int pid = record.getPid();
        int uid = record.getRunningUid();
        if (pid <= 0 || record.isDeathProcess())
            return OperationResult.PROCESS_GONE;
        long expectedStart = record.getStartTime();
        long actualStart = ProcessStat.getStartTime(pid);
        OperationResult identity = classifyIdentity(expectedStart, actualStart);
        if (identity != OperationResult.IDENTITY_MATCHED) {
            if (identity == OperationResult.IDENTITY_MISMATCH) {
                Log.w("拒绝操作已复用 PID: uid=" + uid + " pid=" + pid
                        + " expectedStart=" + expectedStart + " actualStart=" + actualStart);
            }
            return identity;
        }
        boolean success = writeFrozen(uid, pid, state);
        if (!success) {
            Log.w((state == 0 ? "解冻" : "冻结") + " cgroup 写入失败: uid=" + uid + " pid=" + pid);
            return OperationResult.WRITE_FAILED;
        }
        return OperationResult.WRITE_ACCEPTED;
    }

}
