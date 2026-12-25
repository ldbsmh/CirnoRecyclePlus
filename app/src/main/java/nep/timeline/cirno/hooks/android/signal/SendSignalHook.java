package nep.timeline.cirno.hooks.android.signal;

import android.os.Process;

import nep.timeline.cirno.framework.MethodHook;
import nep.timeline.cirno.reflect.CakeHooker;
import nep.timeline.cirno.services.ProcessService;
import nep.timeline.cirno.virtuals.ProcessRecord;

public class SendSignalHook extends MethodHook {
    public SendSignalHook(ClassLoader classLoader) {
        super(classLoader);
    }

    @Override
    public String getTargetClass() {
        return Process.class.getTypeName();
    }

    @Override
    public String getTargetMethod() {
        return "sendSignal";
    }

    @Override
    public Object[] getTargetParam() {
        return new Object[] { int.class, int.class };
    }

    @Override
    public CakeHooker.Callback getTargetHook() {
        return new CakeHooker.Callback() {
            @Override
            public void call(CakeHooker.BeforeHookCallback callback) {
                try {
                    Object[] args = callback.getArgs();
                    if (args.length < 2 || !(args[0] instanceof Integer) || !(args[1] instanceof Integer))
                        return;
                    int pid = (int) args[0];
                    int signal = (int) args[1];
                    if (signal != Process.SIGNAL_KILL)
                        return;
                ProcessRecord processRecord = ProcessService.getProcessRecordByPid(pid);
                if (processRecord == null || processRecord.isDeathProcess())
                    return;

                // 记录命中版本及具体路径；该日志不依赖进程是否处于冻结状态。
                nep.timeline.cirno.log.Log.d("R2.3_KILL_HOOK path=SIGKILL"
                        + " pid=" + pid + " uid=" + processRecord.getRunningUid()
                        + " process=" + processRecord.getProcessName());

                // 正在被 SIGKILL 的进程已经要退出: 这里只移除模块记录，不写 cgroup.freeze=0.
                ProcessService.removeProcessRecordWithoutThawIfCurrent(processRecord, "SIGKILL");
                } catch (Throwable ignored) {
                    // 崩溃处理器本身的 kill 路径不能再被 hook 异常打断。
                }
            }
        };
    }
}
