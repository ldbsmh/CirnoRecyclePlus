package nep.timeline.cirno.client

import android.util.Log
import com.topjohnwu.superuser.Shell

/**
 * system_server 未注入时的常见原因诊断。
 *
 * <p>本模块通过 LSPosed 注入 system_server。部分 root 管理器（APatch / KernelSU 及其分支）
 * 提供「隐藏 SELinux 修改 / SELinux 隐藏」开关；开启后 LSPosed 可能因为 SELinux 策略检查
 * 失败而跳过 system_server 注入，模块自身代码根本没有机会执行。
 * 这里只读取 root 管理器的公开配置/feature 状态，不做任何修改，用于给用户准确提示。
 */
object InjectionDiagnostics {
    private const val TAG = "CirnoInjectionDiag"

    data class Result(
        val hideSelinuxActive: Boolean = false,
        val managerName: String? = null,
    ) {
        val hint: String?
            get() = if (hideSelinuxActive && managerName != null) {
                "检测到 $managerName 开启了「隐藏 SELinux 修改」。LSPosed 在该模式下可能跳过 system_server 注入；" +
                    "请关闭这个开关（APatch：设置 → SELinux 模式；KernelSU 系：设置 → 隐藏 SELinux 修改）并重启手机。"
            } else {
                null
            }
    }

    fun detect(rootOk: Boolean): Result {
        if (!rootOk) return Result()

        // APatch: /data/adb/ap/config 里的 selinux_mode=selinux_hide；旧测试开关可能写 selinux_hide=1.
        val apatchConfig = runShell(
            "cat /data/adb/ap/config 2>/dev/null; " +
                "[ -e /data/adb/ap/selinux_hide ] && echo selinux_hide=1"
        )
        if (isApatchHideConfig(apatchConfig)) {
            return Result(hideSelinuxActive = true, managerName = "APatch")
        }

        // KernelSU / KernelSU Next / SukiSU 等分支: 读 ksud 的 feature 状态.
        val ksuOut = runShell(
            "for k in /data/adb/ksu/bin/ksud /data/adb/ksud /data/adb/ksu/ksud; do " +
                "if [ -x \"\$k\" ]; then \"\$k\" feature get selinux_hide 2>/dev/null; break; fi; done"
        )
        if (isKernelSuHideEnabled(ksuOut)) {
            return Result(hideSelinuxActive = true, managerName = "KernelSU 系 root 管理器")
        }

        return Result()
    }

    /** 解析 APatch 的 key=value 配置，纯函数方便单测。 */
    @JvmStatic
    fun isApatchHideConfig(text: String): Boolean {
        if (text.isBlank()) return false
        return text.lineSequence().any { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@any false
            val key = line.substringBefore('=', "").trim().lowercase()
            val value = line.substringAfter('=', "").trim().lowercase()
            (key == "selinux_mode" && value == "selinux_hide") ||
                (key == "selinux_hide" && value in setOf("1", "true", "on", "yes"))
        }
    }

    /** 解析 `ksud feature get selinux_hide` 的输出，纯函数方便单测。 */
    @JvmStatic
    fun isKernelSuHideEnabled(text: String): Boolean {
        if (text.isBlank()) return false
        return text.lineSequence().any { raw ->
            val line = raw.trim()
            Regex("^Value:\\s*1\\s*$", RegexOption.IGNORE_CASE).matches(line) ||
                Regex("^Status:\\s*enabled\\s*$", RegexOption.IGNORE_CASE).matches(line)
        }
    }

    private fun runShell(command: String): String {
        return try {
            val result = Shell.cmd(command).exec()
            result.out.joinToString("\n")
        } catch (t: Throwable) {
            Log.w(TAG, "读取 root 管理器 SELinux 隐藏状态失败", t)
            ""
        }
    }
}
