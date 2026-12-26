package app.shell

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import io.github.m0use001.planability.desktop.core.DesktopPaths
import com.sun.jna.platform.win32.User32
import com.sun.jna.ptr.IntByReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.time.LocalDate

/**
 * 今日前台应用时长（桌面版的「屏幕时间」数据源；phone-c 2026-12-19）。
 *
 * 为什么能做而不是留空：手机用 `UsageStatsManager` 采前台时长，桌面等价物就是
 * Win32 `GetForegroundWindow` + `GetWindowThreadProcessId`——不需要管理员、不需要钩子、
 * 每 5 秒一次只读查询，成本可以忽略。这样首页的「评分/今日评分」节块与评分详情页
 * 的屏幕时间是**真数据**，不是占位。
 *
 * 睡眠没有桌面来源（手机健康数据），评分里按「未接入」处理且**不扣分**——
 * 绝不拿 0 分钟冒充「睡了 0 小时」去扣用户的分。
 *
 * 落盘：`<数据根>/screen_time.json` = `{"yyyy-M-d": {"chrome": 1234, ...}}`（秒）。
 * 只写本机数据目录，不外发；采样失败（非 Windows / API 取不到）静默跳过，
 * 界面按「未接入」显示，不编数字。
 */
object ScreenTimeTracker {
    /** 采样周期（毫秒）。5s 的精度对「分钟级」统计足够，且 CPU 占用可忽略。 */
    private const val SAMPLE_MS = 5_000L

    /** 今天（yyyy-M-d）。 */
    val day = mutableStateOf("")

    /** 今日各应用前台秒数。 */
    val perApp = mutableStateMapOf<String, Int>()

    val totalSeconds = mutableIntStateOf(0)

    private var scope: CoroutineScope? = null
    private var lastApp: String? = null
    private var lastAt = 0L
    private var ticksSincePersist = 0

    private val file: File get() = File(DesktopPaths.dataDir(), "screen_time.json")

    /** 幂等启动：主窗创建后调一次。 */
    fun start() {
        if (scope != null) return
        load()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { s ->
            s.launch {
                while (true) {
                    delay(SAMPLE_MS)
                    runCatching { tick() }
                }
            }
        }
    }

    private fun tick() {
        val app = foregroundApp() ?: return
        val now = System.currentTimeMillis()
        val today = LocalDate.now().toString()
        if (today != day.value) {
            persist()
            day.value = today
            perApp.clear()
        }
        val prev = lastApp
        val gapMs = if (prev != null && prev == app && lastAt > 0) now - lastAt else 0L
        // 只认「连续两次采样同一应用」的间隔，且上限 4 个周期——睡眠/切换窗口造成的
        // 大空洞不计入，避免把挂机时间算成屏幕时间
        if (gapMs in 1 until SAMPLE_MS * 4) {
            val add = (gapMs / 1000L).toInt().coerceAtLeast(1)
            perApp[app] = (perApp[app] ?: 0) + add
        }
        lastApp = app
        lastAt = now
        totalSeconds.intValue = perApp.values.sum()
        if (++ticksSincePersist >= 12) {  // 约每分钟落一次盘
            ticksSincePersist = 0
            persist()
        }
    }

    /** 前台窗口所属进程的可读名（去扩展名；取不到返回 null）。 */
    private fun foregroundApp(): String? {
        val hwnd = User32.INSTANCE.GetForegroundWindow() ?: return null
        val pid = IntByReference(0)
        User32.INSTANCE.GetWindowThreadProcessId(hwnd, pid)
        if (pid.value == 0) return null
        val p = ProcessHandle.of(pid.value.toLong()).orElse(null) ?: return null
        val cmd = p.info().command().orElse(null)
            ?: p.info().commandLine().orElse(null)?.split(' ')?.firstOrNull()
            ?: return null
        val name = File(cmd).nameWithoutExtension.trim()
        return name.ifBlank { null }?.lowercase()
    }

    /** 今日屏幕分钟（无数据 = null，界面据此显示「未接入」而不是 0）。 */
    fun todayMinutes(): Int? = if (perApp.isEmpty()) null else totalSeconds.intValue / 60

    /** 今日前台排行（秒倒序）。 */
    fun topToday(limit: Int = 6): List<Pair<String, Int>> =
        perApp.entries.sortedByDescending { it.value }.take(limit).map { it.key to it.value }

    private fun load() {
        day.value = LocalDate.now().toString()
        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val today = root.optJSONObject(day.value) ?: return@runCatching
            today.keys().forEach { k -> perApp[k] = today.optInt(k, 0) }
            totalSeconds.intValue = perApp.values.sum()
        }
    }

    private fun persist() {
        if (perApp.isEmpty()) return
        runCatching {
            val root = if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else JSONObject()
            val today = JSONObject()
            perApp.forEach { (k, v) -> today.put(k, v) }
            root.put(day.value, today)
            // 只留最近 30 天，文件不无限膨胀
            val keep = java.time.LocalDate.now().minusDays(29).toString()
            val stale = mutableListOf<String>()
            val it0 = root.keys()
            while (it0.hasNext()) {
                val k = it0.next()
                if (k < keep) stale += k
            }
            stale.forEach { root.remove(it) }
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }
}
