package nep.timeline.cirno.configs.checkers;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Before;
import org.junit.Test;

import nep.timeline.cirno.GlobalVars;
import nep.timeline.cirno.configs.settings.AppOptions;
import nep.timeline.cirno.configs.settings.ApplicationSettings;

/**
 * 纯 JVM 单元测试: 多用户 (包名#userId) 的配置查找.
 *
 * <p>工作资料 / 双开 / 访客里的同一包名是独立用户, 白名单 / 应用选项按 包名#userId 精确
 * 匹配; 手写 JSON 只写裸包名时对所有用户生效; `#!pkg#uid` 可以把单个用户从裸包名白名单里排除.
 */
public class MultiUserConfigTest {
    private ApplicationSettings settings;

    @Before
    public void setUp() {
        settings = new ApplicationSettings();
        GlobalVars.applicationSettings = settings;
    }

    @Test
    public void whiteListIsPerUser() {
        // 不能用 com.tencent.mm: ApplicationSettings 默认白名单里自带 com.tencent.mm#0 / #999.
        settings.whiteApps.add("com.example.chat#11");
        assertTrue(AppConfigs.isWhiteApp("com.example.chat", 11));
        assertFalse("主用户不受其它用户白名单影响", AppConfigs.isWhiteApp("com.example.chat", 0));
        assertFalse(AppConfigs.isWhiteApp("com.example.chat", 999));
    }

    @Test
    public void barePackageWhiteListAppliesToAllUsersWithPerUserExclusion() {
        settings.whiteApps.add("com.example");            // 手写 JSON 的全局白名单
        settings.whiteApps.add("#!com.example#11");       // 面板里给 user 11 关掉
        assertTrue(AppConfigs.isWhiteApp("com.example", 0));
        assertFalse(AppConfigs.isWhiteApp("com.example", 11));
        assertTrue(AppConfigs.isWhiteApp("com.example", 999));
    }

    @Test
    public void appOptionsMatchExactUserThenBarePackage() {
        AppOptions global = new AppOptions();
        global.wakeOnKernelNet = true;
        settings.appOptions.put("com.example", global);   // 裸包名: 所有用户默认值

        AppOptions user11 = new AppOptions();
        user11.wakeOnKernelNet = false;
        settings.appOptions.put("com.example#11", user11); // 精确项优先

        assertTrue(AppConfigs.getOptions("com.example", 0).wakeOnKernelNet);
        assertFalse(AppConfigs.getOptions("com.example", 11).wakeOnKernelNet);
        assertTrue(AppConfigs.getOptions("com.example", 999).wakeOnKernelNet);
        assertFalse("没有配置时是默认值", AppConfigs.getOptions("com.absent", 0).wakeOnKernelNet);
    }

    @Test
    public void wakeOnKernelNetDefaultsOff() {
        assertFalse(new AppOptions().wakeOnKernelNet);
        assertTrue(new AppOptions().wakeOnPush);
    }

    @Test
    public void keyFormat() {
        assertEquals("com.example#11", AppConfigs.key("com.example", 11));
    }
}
