package app.ui.theme

import androidx.compose.runtime.mutableIntStateOf
import io.github.m0use001.planability.desktop.core.DesktopPaths
import org.json.JSONObject
import java.io.File

/**
 * 主题偏好（「我的 → 外观」写入口）。落 config.json 的 `theme` 对象：
 *  - `mode`：0 跟随系统 / 1 浅色 / 2 深色（与手机 `theme.mode` 同编码）；
 *  - `variant`：拼色方案序号 0..3（与手机 `theme.wallpaperVariant` 同义同序）。
 *
 * 写法与 [app.ui.profile.ProfilePane] 同款 merge-patch（只动 theme 键，不吞别的字段）。
 * [AppTheme] 读这里的快照状态，改完即生效、不重启。
 */
object ThemePrefs {
    val mode = mutableIntStateOf(0)
    val variant = mutableIntStateOf(0)

    private val file: File get() = File(DesktopPaths.appRoot(), "config.json")

    fun load() {
        val o = readConfig(file).optJSONObject("theme")
        mode.intValue = (o?.optInt("mode", 0) ?: 0).coerceIn(0, 2)
        variant.intValue = (o?.optInt("variant", 0) ?: 0).coerceIn(0, FIXED_STYLE_COUNT - 1)
    }

    fun setMode(value: Int) = persist(mode = value.coerceIn(0, 2), variant = variant.intValue)

    fun setVariant(value: Int) = persist(mode = mode.intValue, variant = value.coerceIn(0, FIXED_STYLE_COUNT - 1))

    private fun persist(mode: Int, variant: Int) {
        this.mode.intValue = mode
        this.variant.intValue = variant
        runCatching {
            val cur = readConfig(file)
            val out = JSONObject(cur.toString())
            out.put("theme", JSONObject().put("mode", mode).put("variant", variant))
            file.parentFile?.mkdirs()
            file.writeText(out.toString(1), Charsets.UTF_8)
        }
    }

    private fun readConfig(f: File): JSONObject =
        runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())
}
