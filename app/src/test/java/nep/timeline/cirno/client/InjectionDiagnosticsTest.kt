package nep.timeline.cirno.client

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「隐藏 SELinux 修改」状态解析的单元测试。 */
class InjectionDiagnosticsTest {
    @Test
    fun apatchConfigDetectsSelinuxHideMode() {
        assertTrue(InjectionDiagnostics.isApatchHideConfig("selinux_mode=selinux_hide\n"))
        assertTrue(InjectionDiagnostics.isApatchHideConfig("foo=bar\n  selinux_mode = selinux_hide \n"))
        assertTrue(InjectionDiagnostics.isApatchHideConfig("selinux_hide=1\n"))
        assertTrue(InjectionDiagnostics.isApatchHideConfig("selinux_hide=true\n"))
    }

    @Test
    fun apatchConfigIgnoresDisabledOrOtherModes() {
        assertFalse(InjectionDiagnostics.isApatchHideConfig(""))
        assertFalse(InjectionDiagnostics.isApatchHideConfig("selinux_mode=avc_mode\n"))
        assertFalse(InjectionDiagnostics.isApatchHideConfig("selinux_mode=magiskpolicy\n"))
        assertFalse(InjectionDiagnostics.isApatchHideConfig("selinux_hide=0\n"))
        assertFalse(InjectionDiagnostics.isApatchHideConfig("# selinux_mode=selinux_hide\n"))
        assertFalse(InjectionDiagnostics.isApatchHideConfig("other_selinux_mode=selinux_hide\n"))
    }

    @Test
    fun kernelSuFeatureOutputDetectsEnabled() {
        val enabled = """
            Feature: selinux_hide (4)
            Description: SELinux Hide - sanitize /sys/fs/selinux access results for app UIDs
            Value: 1
            Status: enabled
        """.trimIndent()
        assertTrue(InjectionDiagnostics.isKernelSuHideEnabled(enabled))
        assertTrue(InjectionDiagnostics.isKernelSuHideEnabled("Value: 1\n"))
        assertTrue(InjectionDiagnostics.isKernelSuHideEnabled("Status: enabled\n"))
    }

    @Test
    fun kernelSuFeatureOutputIgnoresDisabledOrUnsupported() {
        val disabled = """
            Feature: selinux_hide (4)
            Value: 0
            Status: disabled
        """.trimIndent()
        assertFalse(InjectionDiagnostics.isKernelSuHideEnabled(disabled))
        assertFalse(InjectionDiagnostics.isKernelSuHideEnabled("Feature 'selinux_hide' is not supported by kernel\n"))
        assertFalse(InjectionDiagnostics.isKernelSuHideEnabled("Value: 10\n"))
        assertFalse(InjectionDiagnostics.isKernelSuHideEnabled(""))
    }
}
