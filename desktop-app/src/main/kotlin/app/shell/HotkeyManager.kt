package app.shell

import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinUser
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 全局热键（P0 门 2）：Electron 端**本无**这项能力，属新功能，双方从零做。
 * 选型 = JNA `User32.RegisterHotKey`（Apache-2.0，jna-platform 自带绑定）；
 * JNativeHook 2.1.0 为 LGPL 且 2018 停更，弃用。
 *
 * **产品化必须有的降级路径**：热键是全局独占资源，被别的程序占了就是占了——
 * 探针实测本机 `Ctrl+Alt+P/O` 已被占用，`GetLastError=1409 ERROR_HOTKEY_ALREADY_REGISTERED`。
 * 所以注册失败**不是异常**，是正常分支：记一条 Warning（哪个键没抢到），
 * 功能降级到托盘菜单/窗口内入口，绝不崩溃、绝不静默。
 */
class HotkeyManager {

    data class Binding(val id: Int, val label: String, val mods: Int, val vk: Int, val action: () -> Unit)

    sealed interface Outcome {
        data class Ok(val label: String) : Outcome
        data class Occupied(val label: String, val errorCode: Int) : Outcome
        data class Failed(val label: String, val errorCode: Int) : Outcome
    }

    private val bindings = CopyOnWriteArrayList<Binding>()
    private val outcomes = CopyOnWriteArrayList<Outcome>()
    private var nextId = 1
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    val registered: List<Outcome.Ok> get() = outcomes.filterIsInstance<Outcome.Ok>()

    fun register(label: String, mods: Int, vk: Int, action: () -> Unit): Outcome {
        val id = nextId++
        val ok = User32.INSTANCE.RegisterHotKey(null, id, mods, vk)
        val outcome = if (ok) {
            bindings += Binding(id, label, mods, vk, action)
            Outcome.Ok(label)
        } else {
            val err = Kernel32.INSTANCE.GetLastError()
            // 1409 = ERROR_HOTKEY_ALREADY_REGISTERED（被占用是常态，不是故障）
            if (err == ERROR_HOTKEY_ALREADY_REGISTERED) Outcome.Occupied(label, err) else Outcome.Failed(label, err)
        }
        outcomes += outcome
        return outcome
    }

    /** 起消息循环线程（RegisterHotKey 的 WM_HOTKEY 投递到注册线程的队列）。 */
    fun startMessageLoop() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({
            val msg = WinUser.MSG()
            while (running.get()) {
                val r = User32.INSTANCE.GetMessage(msg, null, 0, 0)
                if (r <= 0) break
                if (msg.message == WM_HOTKEY) {
                    bindings.firstOrNull { it.id == msg.wParam.toInt() }?.let { b ->
                        runCatching { b.action() }
                    }
                }
            }
        }, "hotkey-loop").apply { isDaemon = true; start() }
    }

    fun stop() {
        running.set(false)
        User32.INSTANCE.PostQuitMessage(0)
        bindings.forEach { User32.INSTANCE.UnregisterHotKey(null, it.id) }
        bindings.clear()
        thread?.join(1000)
    }

    companion object {
        const val WM_HOTKEY = 0x0312

        // 默认键位：探针实测本机 Ctrl+Alt+P/O 被占，故选空闲的 Ctrl+Shift+F9/F10。
        const val MOD_CTRL_SHIFT = WinUser.MOD_CONTROL or WinUser.MOD_SHIFT
        const val VK_F9 = 0x78
        const val VK_F10 = 0x79
        const val ERROR_HOTKEY_ALREADY_REGISTERED = 1409
    }
}
