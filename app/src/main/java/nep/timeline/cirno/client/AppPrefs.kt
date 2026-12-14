package nep.timeline.cirno.client

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import nep.timeline.cirno.ui.ThemeMode

/**
 * App 自己的界面偏好 (主题 / 更新检查 / 列表展示).
 *
 * <p>这些设置只影响 App 自己的界面, 不参与 system_server 的冻结逻辑, 所以存在
 * SharedPreferences 里: 不需要 root, 改完立刻生效, 也不会和配置文件的热重载互相干扰.
 *
 * <p>字段全部用 Compose 的 [mutableStateOf]: 设置页改了值之后, 首页 / 应用面板会立即重组,
 * 不需要手动刷新.
 */
object AppPrefs {
    private const val FILE_NAME = "cirno_ui_prefs"

    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_MONET = "monet"
    private const val KEY_THEME_SEED = "theme_seed"
    private const val KEY_AUTO_UPDATE = "auto_update"
    private const val KEY_LAST_UPDATE_CHECK = "last_update_check"
    private const val KEY_BACKGROUND_FIRST = "sort_background_first"
    private const val KEY_SHOW_INACTIVE_PROCESSES = "show_inactive_processes"
    private const val KEY_SHOW_SYSTEM_APPS = "show_system_apps"
    private const val KEY_BG_ENABLED = "background_enabled"
    private const val KEY_BG_ALPHA = "background_alpha"
    private const val KEY_BG_DIM = "background_dim"
    private const val KEY_BG_PRESET = "background_preset"
    private const val KEY_BG_IMAGE = "background_image"
    private const val KEY_BG_HASH = "background_image_sha256"
    private const val KEY_LAST_ANNOUNCEMENT = "last_announcement_id"
    private const val KEY_LAST_ANNOUNCEMENT_CHECK = "last_announcement_check"
    private const val KEY_SHOW_OTHER_USERS = "show_other_users"

    /** 默认主题色: 雪蓝 (和图标里的冰蓝色接近). */
    const val DEFAULT_SEED = 0xFF4A90D9.toInt()

    private var prefs: SharedPreferences? = null

    /** 主题模式: 跟随系统 / 浅色 / 深色. */
    var themeMode by mutableStateOf(ThemeMode.SYSTEM)
        private set

    /** 是否使用 Android 12+ 的莫奈取色 (从壁纸取色). */
    var monetEnabled by mutableStateOf(false)
        private set

    /** 自定义主题色 (ARGB). 莫奈取色开启时忽略. */
    var themeSeed by mutableStateOf(DEFAULT_SEED)
        private set

    /** 打开 App 时自动检查更新. */
    var autoCheckUpdate by mutableStateOf(true)
        private set

    /** 首页把「在后台运行的应用」排到最前面. */
    var sortBackgroundFirst by mutableStateOf(true)
        private set

    /** 应用面板的进程列表显示「未运行 / 未活动的已声明进程」. */
    var showInactiveProcesses by mutableStateOf(true)
        private set

    /**
     * 软件列表是否显示系统应用 (高危).
     *
     * <p>默认关闭. 打开后系统应用会出现在列表里, 但**默认不参与冻结** —— 必须在应用面板里
     * 单独打开「允许冻结此系统应用」才会生效; SystemUI / Settings / providers 等关键包永远硬保护.
     */
    var showSystemApps by mutableStateOf(false)
        private set

    /**
     * 软件列表是否也列出其它安卓用户（工作资料 / 双开 / 访客等）里安装的应用.
     *
     * <p>默认开启. 同一包名在不同用户下是独立的进程和配置（key 为 包名#userId）,
     * 列表里会以 `11#com.example` 这样的后缀区分; 关闭后只列当前用户的包.
     */
    var showOtherUsers by mutableStateOf(true)
        private set

    /** 是否显示自定义背景 (图片 / 内置渐变). */
    var backgroundEnabled by mutableStateOf(false)
        private set

    /** 背景图片不透明度 0..1; 越小越接近原来的纯色背景. */
    var backgroundAlpha by mutableStateOf(0.55f)
        private set

    /** 背景压暗程度 0..0.8, 用来保证深色文字仍然可读. */
    var backgroundDim by mutableStateOf(0.20f)
        private set

    /** 内置渐变编号: 0 = 不使用, 1..4 对应 [nep.timeline.cirno.ui.BUILTIN_BACKGROUNDS]. */
    var backgroundPreset by mutableStateOf(0)
        private set

    /** 用户选择的本地背景文件绝对路径; null 表示没有自定义图片. */
    var backgroundImagePath by mutableStateOf<String?>(null)
        private set

    /**
     * 背景文件的 SHA-256. 导入时记录, 加载前校验.
     *
     * <p>除了安全校验, 它同时充当「背景版本号」: 换一张图时即使保存路径不变,
     * 哈希也会变, 背景解码层就能重新加载, 不会继续显示旧图.
     */
    var backgroundImageHash by mutableStateOf<String?>(null)
        private set

    /** 初始化 (进程内只做一次). 在 Application / Activity 启动时调用. */
    @Synchronized
    fun init(context: Context) {
        if (prefs != null)
            return

        val p = context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
        prefs = p
        themeMode = ThemeMode.fromValue(p.getInt(KEY_THEME_MODE, ThemeMode.SYSTEM.value))
        monetEnabled = p.getBoolean(KEY_MONET, false)
        themeSeed = p.getInt(KEY_THEME_SEED, DEFAULT_SEED)
        autoCheckUpdate = p.getBoolean(KEY_AUTO_UPDATE, true)
        sortBackgroundFirst = p.getBoolean(KEY_BACKGROUND_FIRST, true)
        showInactiveProcesses = p.getBoolean(KEY_SHOW_INACTIVE_PROCESSES, true)
        showSystemApps = p.getBoolean(KEY_SHOW_SYSTEM_APPS, false)
        showOtherUsers = p.getBoolean(KEY_SHOW_OTHER_USERS, true)
        backgroundEnabled = p.getBoolean(KEY_BG_ENABLED, false)
        backgroundAlpha = p.getFloat(KEY_BG_ALPHA, 0.55f).coerceIn(0.05f, 1f)
        backgroundDim = p.getFloat(KEY_BG_DIM, 0.20f).coerceIn(0f, 0.8f)
        backgroundPreset = p.getInt(KEY_BG_PRESET, 0).coerceIn(0, 4)
        backgroundImagePath = p.getString(KEY_BG_IMAGE, null)
        backgroundImageHash = p.getString(KEY_BG_HASH, null)
    }

    /** 上一次已经展示过的公告去重键 (id + level + 内容指纹); 变了才算「有新公告」. */
    fun lastAnnouncementId(): String? = prefs?.getString(KEY_LAST_ANNOUNCEMENT, null)

    /** 记下这条公告已经展示过, 之后同样的内容不再重复弹. */
    fun markAnnouncementSeen(id: String) {
        if (id.isEmpty())
            return
        edit { it.putString(KEY_LAST_ANNOUNCEMENT, id) }
    }

    /** 上次拉取公告的时间 (epoch 毫秒), 用来限制「回到前台就拉」的频率. */
    fun lastAnnouncementCheckAt(): Long = prefs?.getLong(KEY_LAST_ANNOUNCEMENT_CHECK, 0L) ?: 0L

    /** 记录一次公告拉取 (不管成功、失败还是没公告). */
    fun markAnnouncementChecked(at: Long = System.currentTimeMillis()) {
        edit { it.putLong(KEY_LAST_ANNOUNCEMENT_CHECK, at) }
    }

    fun updateThemeMode(value: ThemeMode) {
        if (themeMode == value)
            return
        themeMode = value
        edit { it.putInt(KEY_THEME_MODE, value.value) }
    }

    fun updateMonetEnabled(enabled: Boolean) {
        if (monetEnabled == enabled)
            return
        monetEnabled = enabled
        edit { it.putBoolean(KEY_MONET, enabled) }
    }

    fun updateThemeSeed(argb: Int) {
        if (themeSeed == argb)
            return
        themeSeed = argb
        edit { it.putInt(KEY_THEME_SEED, argb) }
    }

    fun updateAutoCheckUpdate(enabled: Boolean) {
        if (autoCheckUpdate == enabled)
            return
        autoCheckUpdate = enabled
        edit { it.putBoolean(KEY_AUTO_UPDATE, enabled) }
    }

    fun updateSortBackgroundFirst(enabled: Boolean) {
        if (sortBackgroundFirst == enabled)
            return
        sortBackgroundFirst = enabled
        edit { it.putBoolean(KEY_BACKGROUND_FIRST, enabled) }
    }

    fun updateShowInactiveProcesses(enabled: Boolean) {
        if (showInactiveProcesses == enabled)
            return
        showInactiveProcesses = enabled
        edit { it.putBoolean(KEY_SHOW_INACTIVE_PROCESSES, enabled) }
    }

    fun updateShowSystemApps(enabled: Boolean) {
        if (showSystemApps == enabled)
            return
        showSystemApps = enabled
        edit { it.putBoolean(KEY_SHOW_SYSTEM_APPS, enabled) }
    }

    fun updateShowOtherUsers(enabled: Boolean) {
        if (showOtherUsers == enabled)
            return
        showOtherUsers = enabled
        edit { it.putBoolean(KEY_SHOW_OTHER_USERS, enabled) }
    }

    fun updateBackgroundEnabled(enabled: Boolean) {
        if (backgroundEnabled == enabled)
            return
        backgroundEnabled = enabled
        edit { it.putBoolean(KEY_BG_ENABLED, enabled) }
    }

    fun updateBackgroundPreset(index: Int) {
        val safe = index.coerceIn(0, 4)
        if (backgroundPreset == safe)
            return
        backgroundPreset = safe
        edit { it.putInt(KEY_BG_PRESET, safe) }
    }

    /**
     * 拖动透明度 / 压暗滑条时只更新内存状态, 让全屏背景实时预览;
     * 松手后调用 [commitBackgroundAlpha] / [commitBackgroundDim] 才落盘.
     */
    fun updateBackgroundAlpha(value: Float, persist: Boolean = true) {
        val safe = value.coerceIn(0.05f, 1f)
        if (backgroundAlpha == safe)
            return
        backgroundAlpha = safe
        if (persist)
            edit { it.putFloat(KEY_BG_ALPHA, safe) }
    }

    fun commitBackgroundAlpha() {
        edit { it.putFloat(KEY_BG_ALPHA, backgroundAlpha) }
    }

    fun updateBackgroundDim(value: Float, persist: Boolean = true) {
        val safe = value.coerceIn(0f, 0.8f)
        if (backgroundDim == safe)
            return
        backgroundDim = safe
        if (persist)
            edit { it.putFloat(KEY_BG_DIM, safe) }
    }

    fun commitBackgroundDim() {
        edit { it.putFloat(KEY_BG_DIM, backgroundDim) }
    }

    /**
     * 设置自定义背景图片路径和哈希; 传 null 表示移除图片, 只保留内置渐变.
     *
     * <p>哈希除了用于加载前校验, 也作为背景的「版本」: 保存路径固定为同一个文件,
     * 只改路径字符串不会触发 Compose 重新加载, 但哈希变化会.
     */
    fun updateBackgroundImage(path: String?, sha256: String? = null) {
        backgroundImagePath = path
        backgroundImageHash = sha256
        if (path != null) {
            backgroundPreset = 0
            backgroundEnabled = true
            edit {
                it.putString(KEY_BG_IMAGE, path)
                if (sha256 != null)
                    it.putString(KEY_BG_HASH, sha256)
                else
                    it.remove(KEY_BG_HASH)
                it.putInt(KEY_BG_PRESET, 0)
                it.putBoolean(KEY_BG_ENABLED, true)
            }
        } else {
            edit {
                it.remove(KEY_BG_IMAGE)
                it.remove(KEY_BG_HASH)
            }
        }
    }

    /** 旧版本没有记录哈希时, 首次加载后补记一次, 避免之后每次都被当成「无基线」. */
    fun updateBackgroundImageHash(sha256: String?) {
        if (backgroundImageHash == sha256)
            return
        backgroundImageHash = sha256
        edit {
            if (sha256 != null)
                it.putString(KEY_BG_HASH, sha256)
            else
                it.remove(KEY_BG_HASH)
        }
    }

    /** 上次检查更新的时间 (epoch 毫秒), 0 表示还没检查过. */
    fun lastUpdateCheckAt(): Long = prefs?.getLong(KEY_LAST_UPDATE_CHECK, 0L) ?: 0L

    /** 记录一次检查更新 (不管成功还是失败, 都算检查过, 避免失败时每次开 App 都重试). */
    fun markUpdateChecked(at: Long = System.currentTimeMillis()) {
        edit { it.putLong(KEY_LAST_UPDATE_CHECK, at) }
    }

    /** 导出 / 导入用的界面偏好快照 (不含背景图片路径, 图片文件无法跨设备搬运). */
    data class UiPrefsSnapshot(
        val themeMode: Int,
        val monetEnabled: Boolean,
        val themeSeed: Int,
        val autoCheckUpdate: Boolean,
        val sortBackgroundFirst: Boolean,
        val showInactiveProcesses: Boolean,
        val backgroundEnabled: Boolean,
        val backgroundAlpha: Float,
        val backgroundDim: Float,
        val backgroundPreset: Int,
    )

    fun snapshot(): UiPrefsSnapshot = UiPrefsSnapshot(
        themeMode = themeMode.value,
        monetEnabled = monetEnabled,
        themeSeed = themeSeed,
        autoCheckUpdate = autoCheckUpdate,
        sortBackgroundFirst = sortBackgroundFirst,
        showInactiveProcesses = showInactiveProcesses,
        backgroundEnabled = backgroundEnabled,
        backgroundAlpha = backgroundAlpha,
        backgroundDim = backgroundDim,
        backgroundPreset = backgroundPreset,
    )

    /** 应用导入的界面偏好; 非法值会被夹到安全范围. */
    fun restoreSnapshot(snapshot: UiPrefsSnapshot) {
        updateThemeMode(ThemeMode.fromValue(snapshot.themeMode))
        updateMonetEnabled(snapshot.monetEnabled)
        updateThemeSeed(snapshot.themeSeed)
        updateAutoCheckUpdate(snapshot.autoCheckUpdate)
        updateSortBackgroundFirst(snapshot.sortBackgroundFirst)
        updateShowInactiveProcesses(snapshot.showInactiveProcesses)
        updateBackgroundEnabled(snapshot.backgroundEnabled)
        updateBackgroundAlpha(snapshot.backgroundAlpha)
        updateBackgroundDim(snapshot.backgroundDim)
        updateBackgroundPreset(snapshot.backgroundPreset)
    }

    private fun edit(block: (SharedPreferences.Editor) -> Unit) {
        val p = prefs ?: return
        val editor = p.edit()
        block(editor)
        editor.apply()
    }
}
