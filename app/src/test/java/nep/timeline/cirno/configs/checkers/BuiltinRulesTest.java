package nep.timeline.cirno.configs.checkers;

import com.google.gson.Gson;

import org.junit.Before;
import org.junit.Test;

import nep.timeline.cirno.GlobalVars;
import nep.timeline.cirno.configs.settings.AppOptions;
import nep.timeline.cirno.configs.settings.ApplicationSettings;
import nep.timeline.cirno.utils.SystemAppGuard;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 纯 JVM 单元测试: 装完之后手改内置保护规则的两套列表.
 *
 * <p>覆盖点:
 * <ul>
 *     <li>{@code extraFreezeAllowedApps} 是 map 布尔: {@code "包名": true} 才生效,
 *         兼容老预览版的数组写法, {@code 包名#userId} 精确项优先于裸包名;</li>
 *     <li>强制忽略规则能覆盖硬保护名单, 但 {@code android} (system_server 自身) 永远不能;</li>
 *     <li>{@code extraProtectedApps} 仍然能反向保护;</li>
 *     <li>各 OEM 桌面在硬保护名单里.</li>
 * </ul>
 */
public class BuiltinRulesTest {
    private ApplicationSettings settings;
    private final Gson gson = new Gson();

    @Before
    public void setUp() {
        settings = new ApplicationSettings();
        GlobalVars.applicationSettings = settings;
    }

    @Test
    public void forceFreezeMapMatchesPackageAndUser() {
        settings.extraFreezeAllowedApps.put("com.example#0", true);
        settings.extraFreezeAllowedApps.put("com.other", true);
        settings.extraFreezeAllowedApps.put("com.off#0", false);

        assertTrue(AppConfigs.isForceFreeze("com.example", 0));
        assertFalse("不同用户不串味", AppConfigs.isForceFreeze("com.example", 10));
        assertTrue("只写包名对所有用户生效", AppConfigs.isForceFreeze("com.other", 999));
        assertFalse("精确项 false 优先于裸包名", AppConfigs.isForceFreeze("com.off", 0));
        assertFalse(AppConfigs.isForceFreeze("com.absent", 0));
    }

    @Test
    public void forceFreezeOverridesHardBlockAndSystemGate() {
        settings.extraFreezeAllowedApps.put("com.android.systemui#0", true);
        settings.extraFreezeAllowedApps.put("com.miui.gallery#0", true);

        assertTrue("硬保护名单也能强制放开", AppConfigs.isForceFreeze("com.android.systemui", 0));
        assertTrue("系统应用不需要再点面板开关",
                AppConfigs.isSystemFreezeAllowed("com.miui.gallery", 0));
        assertTrue(AppConfigs.isSystemFreezeAllowed("com.android.systemui", 0));
    }

    @Test
    public void forceFreezeCannotReleaseSystemServer() {
        settings.extraFreezeAllowedApps.put("android", true);

        assertFalse("android 是 system_server 自身, 永远不放行",
                AppConfigs.isForceFreeze("android", 0));
        assertTrue(SystemAppGuard.isNeverFreezable("android"));
        assertFalse(AppConfigs.isSystemFreezeAllowed("android", 0));
    }

    @Test
    public void extraProtectedStillWorks() {
        settings.extraProtectedApps.add("com.example#0");
        settings.extraProtectedApps.add("com.other");

        assertTrue(AppConfigs.isExtraProtected("com.example", 0));
        assertFalse(AppConfigs.isExtraProtected("com.example", 10));
        assertTrue("只写包名对所有用户生效", AppConfigs.isExtraProtected("com.other", 999));
    }

    @Test
    public void systemFreezeOptionNeedsExplicitSwitch() {
        AppOptions allowed = new AppOptions();
        allowed.freezeSystemApp = true;

        settings.appOptions.put("com.miui.gallery#0", allowed);
        assertTrue(AppConfigs.isSystemFreezeOption("com.miui.gallery", 0));

        settings.appOptions.put("com.android.systemui#0", allowed);
        assertFalse("硬保护名单下的面板开关永远 false",
                AppConfigs.isSystemFreezeOption("com.android.systemui", 0));
        settings.appOptions.put("android#0", allowed);
        assertFalse("android 是 NEVER_FREEZABLE, 即使写了面板开关也永远 false",
                AppConfigs.isSystemFreezeOption("android", 0));
        assertFalse("没配置时默认 false", AppConfigs.isSystemFreezeOption("com.miui.voiceassist", 0));
    }

    @Test
    public void launchersAreHardBlocked() {
        assertTrue(SystemAppGuard.isHardBlocked("com.miui.home"));
        assertTrue(SystemAppGuard.isHardBlocked("com.android.launcher3"));
        assertTrue(SystemAppGuard.isHardBlocked("com.mi.android.globallauncher"));
        assertTrue(SystemAppGuard.isHardBlocked("com.sec.android.app.launcher"));
        assertTrue(SystemAppGuard.isHardBlocked("com.hihonor.android.launcher"));
        assertTrue(SystemAppGuard.isHardBlocked("net.oneplus.launcher"));
        assertTrue(SystemAppGuard.isHardBlocked("com.android.server.telecom"));
        assertTrue(SystemAppGuard.isHardBlocked("com.android.networkstack"));
        assertTrue(SystemAppGuard.isHardBlocked("com.android.networkstack.tethering"));
        assertTrue(SystemAppGuard.isHardBlocked("com.android.bluetooth"));
        assertFalse("普通系统应用不在硬保护名单", SystemAppGuard.isHardBlocked("com.miui.gallery"));
    }

    @Test
    public void adapterAcceptsLegacyArrayAndNewMap() {
        // 更早的预览版写的是数组, 读入后按「每项都是 true」处理.
        ApplicationSettings legacy = gson.fromJson(
                "{\"extraFreezeAllowedApps\":[\"com.example#0\"]}", ApplicationSettings.class);
        GlobalVars.applicationSettings = legacy;
        assertTrue(AppConfigs.isForceFreeze("com.example", 0));

        // 新格式: map 布尔, false 表示不放开.
        ApplicationSettings modern = gson.fromJson(
                "{\"extraFreezeAllowedApps\":{\"com.example#0\":true,\"com.other#0\":false}}",
                ApplicationSettings.class);
        GlobalVars.applicationSettings = modern;
        assertTrue(AppConfigs.isForceFreeze("com.example", 0));
        assertFalse(AppConfigs.isForceFreeze("com.other", 0));

        // 写回时保留 false 精确覆盖项, 不能让它回落到全局包名规则.
        String json = gson.toJson(modern);
        assertTrue(json.contains("\"com.example#0\":true"));
        assertTrue(json.contains("\"com.other#0\":false"));
    }

    @Test
    public void adapterIsFailClosedAndPreservesFalseOverride() {
        // 非布尔值不再被当成 true, 防止手写配置时意外放开硬保护.
        ApplicationSettings parsed = gson.fromJson(
                "{\"extraFreezeAllowedApps\":{\"com.string\":\"false\",\"com.number\":0,\"com.null\":null,\"com.object\":{}}}",
                ApplicationSettings.class);
        GlobalVars.applicationSettings = parsed;
        assertFalse(AppConfigs.isForceFreeze("com.string", 0));
        assertFalse(AppConfigs.isForceFreeze("com.number", 0));
        assertFalse(AppConfigs.isForceFreeze("com.null", 0));
        assertFalse(AppConfigs.isForceFreeze("com.object", 0));

        parsed.extraFreezeAllowedApps.put("com.example", true);
        parsed.extraFreezeAllowedApps.put("com.example#0", false);
        parsed.extraFreezeAllowedApps.put("com.null-value", null);
        String json = gson.toJson(parsed);
        assertFalse("null 项不写回, 避免变成 false 精确覆盖", json.contains("com.null-value"));
        ApplicationSettings roundTrip = gson.fromJson(json, ApplicationSettings.class);
        GlobalVars.applicationSettings = roundTrip;
        assertFalse("精确 false 覆盖裸包名 true", AppConfigs.isForceFreeze("com.example", 0));
        assertTrue("其他用户仍受裸包名 true 影响", AppConfigs.isForceFreeze("com.example", 10));
    }

    @Test
    public void builtinWhitelistLookup() {
        assertTrue(AppConfigs.isBuiltinWhitelisted("com.android.systemui"));
        assertFalse(AppConfigs.isBuiltinWhitelisted("com.example.app"));
        assertFalse(AppConfigs.isBuiltinWhitelisted(null));
    }
}
