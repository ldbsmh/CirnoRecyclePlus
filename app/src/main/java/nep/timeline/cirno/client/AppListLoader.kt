package nep.timeline.cirno.client

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.util.Log
import nep.timeline.cirno.CommonConstants
import nep.timeline.cirno.utils.PKGUtils

/** 软件列表读取结果。 */
data class AppListLoadResult(
    val apps: List<ApplicationInfo>,
    val labels: Map<String, String>,
    val rawCount: Int,
    val error: String? = null,
    val notice: String? = null,
)

/**
 * 读取已安装应用列表，带多种回退。
 *
 * <p>部分 ROM 上 `getInstalledApplications` 会抛异常或返回空列表；
 * 以前这里没有兜底，异常会让页面永远停在「正在读取应用列表」。
 * 现在依次尝试：已安装应用 → 已安装包 → 可启动应用（launcher），
 * 并在全部失败时把原因交给界面显示，而不是静默空白。
 */
object AppListLoader {
    private const val TAG = "CirnoAppList"

    fun load(context: Context, showSystemApps: Boolean): AppListLoadResult {
        val pm = context.packageManager
        var lastError: Throwable? = null
        var fallback: String? = null

        fun attempt(name: String, read: () -> List<ApplicationInfo>): List<ApplicationInfo>? {
            return try {
                val list = read()
                if (list.isEmpty()) {
                    Log.w(TAG, "读取应用列表($name)返回空")
                    null
                } else {
                    list
                }
            } catch (t: Throwable) {
                lastError = t
                Log.w(TAG, "读取应用列表($name)失败", t)
                null
            }
        }

        // 列表不需要每个应用的 meta-data；传 0 可以少解析一遍 manifest，启动更快.
        var raw = attempt("getInstalledApplications") { pm.getInstalledApplications(0) }

        if (raw == null) {
            @Suppress("DEPRECATION")
            raw = attempt("getInstalledPackages") {
                pm.getInstalledPackages(0).mapNotNull { it.applicationInfo }
            }
            if (raw != null) fallback = "installedPackages"
        }

        if (raw == null) {
            @Suppress("DEPRECATION")
            raw = attempt("launcher") {
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                pm.queryIntentActivities(intent, 0).mapNotNull { it.activityInfo?.applicationInfo }
            }
            if (raw != null) fallback = "launcher"
        }

        if (raw == null) {
            val detail = lastError?.let { t ->
                val message = t.message?.takeIf { it.isNotBlank() }
                if (message != null) "${t.javaClass.simpleName}: $message" else t.javaClass.simpleName
            }
            return AppListLoadResult(
                apps = emptyList(),
                labels = emptyMap(),
                rawCount = 0,
                error = detail ?: "系统没有返回任何应用",
            )
        }

        // 「显示系统软件」打开时列出全部已安装的包 (SystemUI / 设置 / 桌面 / 相册 / 超级小爱…),
        // 一个都不藏: 关键组件只是显示出来, 冻结仍然被硬保护名单挡住.
        // 关着的时候只列用户应用, Google 全家桶例外 (需要在面板里单独放行后才会冻结).
        val filtered = raw
            .distinctBy { it.uid.toString() + "#" + it.packageName }
            .filter { info ->
                if (showSystemApps) {
                    true
                } else {
                    CommonConstants.isGoogleFamily(info.packageName) || !PKGUtils.isSystemApp(info)
                }
            }

        val labels = filtered.associate { info ->
            info.packageName to runCatching { info.loadLabel(pm).toString() }
                .getOrDefault(info.packageName)
                .ifBlank { info.packageName }
        }

        val notice = when {
            fallback == "launcher" ->
                "无法读取完整应用列表，已回退为只显示可以启动的应用。若缺少应用，请在系统设置中允许本应用读取应用列表后重试。"
            filtered.isEmpty() && raw.isNotEmpty() && !showSystemApps ->
                "已读取到 ${raw.size} 个应用，但当前关闭了「显示系统软件」，全部被过滤了。可在设置中打开「显示系统软件」后重试。"
            else -> null
        }

        return AppListLoadResult(
            apps = filtered,
            labels = labels,
            rawCount = raw.size,
            error = null,
            notice = notice,
        )
    }
}
