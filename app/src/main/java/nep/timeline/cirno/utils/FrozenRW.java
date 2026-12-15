package nep.timeline.cirno.utils;

import android.os.Process;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

import nep.timeline.cirno.log.Log;
import nep.timeline.cirno.services.FreezerService;
import nep.timeline.cirno.threads.FreezerHandler;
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

    /** cgroup.events 中读取到的内核状态；UNKNOWN 表示接口不可用或格式不支持。 */
    public enum KernelState {
        FROZEN,
        THAWED,
        PROCESS_GONE,
        IDENTITY_MISMATCH,
        UNKNOWN
    }

    public static final String cgroupV2 = "/sys/fs/cgroup";
    private static final boolean cgroupV2SysAppIsolated;

    static {
        String path = "/sys/fs/cgroup/uid_1000/cgroup.freeze";
        cgroupV2SysAppIsolated = !Files.exists(Paths.get(path));
    }

    private static String processCgroupPath(int uid, int pid) {
        if (!cgroupV2SysAppIsolated)
            return cgroupV2 + "/uid_" + uid + "/pid_" + pid;
        if (uid < Process.FIRST_APPLICATION_UID)
            return cgroupV2 + "/system/uid_" + uid + "/pid_" + pid;
        return cgroupV2 + "/apps/uid_" + uid + "/pid_" + pid;
    }

    private static boolean writeFrozen(int uid, int pid, int frozenState) {
        return RWUtils.writeFrozen(processCgroupPath(uid, pid) + "/cgroup.freeze", frozenState);
    }

    /**
     * 解析 cgroup.events 的 frozen 字段。返回 null 表示字段不存在或内容无法解析。
     * 独立成纯函数，避免把内核文件格式判断散落在状态核验流程中。
     */
    public static Boolean parseKernelFrozenState(List<String> lines) {
        if (lines == null)
            return null;
        for (String line : lines) {
            if (line == null)
                continue;
            String[] parts = line.trim().split("\\s+");
            if (parts.length != 2 || !"frozen".equals(parts[0]))
                continue;
            if ("1".equals(parts[1]))
                return Boolean.TRUE;
            if ("0".equals(parts[1]))
                return Boolean.FALSE;
            return null;
        }
        return null;
    }

    /** 读取内核最终状态；调用方应在后台线程执行，不能放进 AMS/WMS 热路径。 */
    public static KernelState readKernelState(ProcessRecord record) {
        if (record == null || record.getPid() <= 0 || record.isDeathProcess())
            return KernelState.PROCESS_GONE;
        int pid = record.getPid();
        long expectedStart = record.getStartTime();
        long actualStart = ProcessStat.getStartTime(pid);
        OperationResult identity = classifyIdentity(expectedStart, actualStart);
        if (identity == OperationResult.PROCESS_GONE)
            return KernelState.PROCESS_GONE;
        if (identity != OperationResult.IDENTITY_MATCHED)
            return KernelState.IDENTITY_MISMATCH;
        try {
            List<String> lines = Files.readAllLines(
                    Paths.get(processCgroupPath(record.getRunningUid(), pid) + "/cgroup.events"),
                    StandardCharsets.UTF_8);
            Boolean frozen = parseKernelFrozenState(lines);
            if (frozen == null)
                return KernelState.UNKNOWN;
            return frozen ? KernelState.FROZEN : KernelState.THAWED;
        } catch (Throwable ignored) {
            return KernelState.UNKNOWN;
        }
    }

    /**
     * cgroup.freeze 写入是异步请求。用 Freezer 专用线程做有限次数的只读核验，
     * 不阻塞调用者（尤其是持有 AMS/WMS 锁的快速解冻 Hook）。
     * 这里只记录内核状态，不直接改 Java 标记；状态修复由后续 reconcile 完成。
     */
    private static void scheduleKernelVerification(ProcessRecord record, int expectedState,
                                                   long operationToken) {
        final int[] delays = new int[] { 80, 220, 500 };
        final String operation = expectedState == 1 ? "FREEZE" : "THAW";
        final Runnable[] check = new Runnable[1];
        final int[] attempt = new int[] { 0 };
        check[0] = () -> {
            // 同一 ProcessRecord 在核验窗口内又发生了相反操作：丢弃旧任务，避免误报竞态。
            if (!record.isCurrentFreezerOperation(operationToken)) {
                Log.d("cgroup 状态核验丢弃旧操作: op=" + operation + " pid=" + record.getPid()
                        + " seq=" + operationToken + " currentSeq=" + record.getFreezerOperationSequence());
                return;
            }
            attempt[0]++;
            KernelState actual = readKernelState(record);
            // 读取 cgroup.events 期间可能有新的相反操作提交；确认前再次校验 token，
            // 并由 ProcessRecord 内部状态账本做最终原子校验，防止旧读数覆盖新请求。
            if (!record.isCurrentFreezerOperation(operationToken)) {
                Log.d("cgroup 状态核验读取期间操作已更新: op=" + operation + " pid=" + record.getPid()
                        + " seq=" + operationToken + " currentSeq=" + record.getFreezerOperationSequence());
                return;
            }
            boolean matched = expectedState == 1
                    ? actual == KernelState.FROZEN
                    : actual == KernelState.THAWED;
            if (matched) {
                if (record.confirmKernelFreezerState(operationToken, expectedState)) {
                    Log.d("cgroup 内核状态已确认: op=" + operation + " uid=" + record.getRunningUid()
                            + " pid=" + record.getPid() + " seq=" + operationToken
                            + " attempt=" + attempt[0]);
                    // Recompute UID-wide frozen/reporting state only after the asynchronous kernel
                    // transition is confirmed. This callback runs on FreezerHandler, not AMS/WMS.
                    FreezerService.updateReportedState(record.getAppRecord());
                } else {
                    Log.d("cgroup 状态核验确认时操作已过期: op=" + operation + " pid=" + record.getPid()
                            + " seq=" + operationToken);
                }
                return;
            }
            if (actual == KernelState.PROCESS_GONE || actual == KernelState.IDENTITY_MISMATCH) {
                record.markFreezerVerificationExhausted(operationToken);
                Log.w("cgroup 状态核验终止: op=" + operation + " pid=" + record.getPid()
                        + " seq=" + operationToken + " result=" + actual);
                return;
            }
            if (attempt[0] < delays.length) {
                FreezerHandler.handler.postDelayed(check[0], delays[attempt[0]]);
                return;
            }
            record.markFreezerVerificationExhausted(operationToken);
            Log.w("cgroup 状态核验未匹配: op=" + operation + " uid=" + record.getRunningUid()
                    + " pid=" + record.getPid() + " seq=" + operationToken + " expected=" + expectedState
                    + " actual=" + actual + " attempts=" + attempt[0]);
        };
        FreezerHandler.handler.postDelayed(check[0], delays[0]);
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

        /*
         * FreezerService 的常规路径持有全局 LOCK，但 Activity/WMS 快速解冻路径刻意不拿该锁。
         * 因此同一 ProcessRecord 可能同时收到 freeze 与 thaw。只用 operationToken 取消旧核验
         * 并不能阻止旧的 cgroup 写入在新写入之后落地。以记录对象为粒度串行化「身份检查 +
         * cgroup 写入 + 核验 token 分配」，保证同一记录最后发出的状态请求顺序明确。
         *
         * 不在此锁内执行 Binder 调用或等待内核状态；cgroup.events 仍由 FreezerHandler 异步读取。
         */
        synchronized (record) {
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

            // 同方向请求在核验窗口内合并：多个 Activity/Binder/配置 Hook 可能在很短时间
            // 内重复要求 THAW。重复写入会不断递增 seq，使前一次有效核验全部变成 stale，
            // 形成请求风暴。复用当前 token 和已排队核验，不重复写 cgroup。
            int coalesced = record.coalesceFreezerOperationIfPending(state);
            if (coalesced > 0) {
                // 每个核验窗口只记一条合并日志，避免把请求风暴转化为日志风暴。
                if (coalesced == 1) {
                    Log.d("cgroup 同方向请求已合并: op=" + (state == 0 ? "THAW" : "FREEZE")
                            + " uid=" + uid + " pid=" + pid
                            + " seq=" + record.getFreezerOperationSequence());
                }
                return OperationResult.WRITE_ACCEPTED;
            }

            // token 与写入在同一临界区内分配；后续相反操作会使旧核验任务失效。
            long operationToken = record.nextFreezerOperationToken(state);
            boolean success = writeFrozen(uid, pid, state);
            if (!success) {
                record.markFreezerWriteFailed(operationToken);
                Log.w((state == 0 ? "解冻" : "冻结") + " cgroup 写入失败: uid=" + uid + " pid=" + pid
                        + " seq=" + operationToken);
                return OperationResult.WRITE_FAILED;
            }
            Log.d("cgroup 状态请求已提交: op=" + (state == 0 ? "THAW" : "FREEZE")
                    + " uid=" + uid + " pid=" + pid + " seq=" + operationToken);
            scheduleKernelVerification(record, state, operationToken);
            return OperationResult.WRITE_ACCEPTED;
        }
    }

}
