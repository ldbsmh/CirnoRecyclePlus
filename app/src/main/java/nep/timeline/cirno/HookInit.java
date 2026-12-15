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
        XposedLog.i("CIRNO_BUILD_MARKER=R2.4-20261215-B"
                + " version=" + nep.timeline.cirno.BuildConfig.VERSION_NAME
                + " versionCode=" + nep.timeline.cirno.BuildConfig.VERSION_CODE);
        nep.timeline.cirno.log.Log.i("CIRNO_BUILD_MARKER=R2.4-20261215-B"
                + " version=" + nep.timeline.cirno.BuildConfig.VERSION_NAME
                + " versionCode=" + nep.timeline.cirno.BuildConfig.VERSION_CODE);

        try {
            File source = new File(GlobalVars.LOG_DIR, "current.log");
            File dest = new File(GlobalVars.LOG_DIR, "last.log");
            boolean delete = dest.delete();
            boolean renameTo = source.renameTo(dest);
            AndroidHooks.start(classLoader);
        } catch (Throwable throwable) {
            XposedLog.e("Hook failed:", throwable);
        }
    }
}