package nep.timeline.cirno;

import androidx.annotation.NonNull;

import java.io.File;

import io.github.libxposed.api.XposedModule;
import nep.timeline.cirno.framework.XposedInstance;
import nep.timeline.cirno.log.XposedLog;
import nep.timeline.cirno.master.AndroidHooks;
import nep.timeline.cirno.reflect.CakeHooker;

public class HookInit extends XposedModule {
    @Override
    public void onModuleLoaded(@NonNull ModuleLoadedParam param) {
        XposedInstance.setModule(this);
        CakeHooker.setXposedModule(this);
    }

    @Override
    public void onSystemServerStarting(@NonNull SystemServerStartingParam param) {
        ClassLoader classLoader = param.getClassLoader();
        CakeHooker.setHostClassLoader(classLoader);

        // 固定构建标识：用于确认设备实际加载的模块版本，避免把旧 APK 的日志误判为新源码行为。
        XposedLog.i("CIRNO_BUILD_MARKER=R3.0-20261215-H"
                + " version=" + nep.timeline.cirno.BuildConfig.VERSION_NAME
                + " versionCode=" + nep.timeline.cirno.BuildConfig.VERSION_CODE);
        nep.timeline.cirno.log.Log.i("CIRNO_BUILD_MARKER=R3.0-20261215-H"
                + " version=" + nep.timeline.cirno.BuildConfig.VERSION_NAME
                + " versionCode=" + nep.timeline.cirno.BuildConfig.VERSION_CODE);

        try {
            // 开机/重启时把上一次的日志轮转到 last: 信息档和调试档各轮转各的, 互不影响.
            rotateOnStartup("current.log", "last.log");
            rotateOnStartup("current.debug.log", "last.debug.log");
            AndroidHooks.start(classLoader);
        } catch (Throwable throwable) {
            XposedLog.e("Hook failed:", throwable);
        }
    }

    /** 把 current 文件改名为 last (旧的 last 先删掉); 文件不存在或改名失败都不算错. */
    private static void rotateOnStartup(String currentName, String lastName) {
        File source = new File(GlobalVars.LOG_DIR, currentName);
        if (!source.exists())
            return;
        File dest = new File(GlobalVars.LOG_DIR, lastName);
        dest.delete();
        source.renameTo(dest);
    }
}
