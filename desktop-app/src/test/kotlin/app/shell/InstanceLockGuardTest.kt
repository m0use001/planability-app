package app.shell

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 实例锁同名判据门（2026-12-19 打包实锤）。
 *
 * 旧版 `electronRunning()` 按进程名 "Planability.exe" 判旧 Electron；打包版自己也叫这个名
 * → 异步探测撞见自己 exit(3)，空机永远起不来。修法=同名+异路径才算外进程。
 */
class InstanceLockGuardTest {

	@Test
	fun `same executable is not an electron rival`() {
		val self = "D:\\apps\\Planability\\Planability.exe"
		assertFalse(InstanceLock.isForeignSameName(self, self)) // 自身
		assertFalse(InstanceLock.isForeignSameName(self.replace('\\', '/'), self), "路径分隔符归一后仍是自身")
		assertFalse(InstanceLock.isForeignSameName("D:\\apps\\PLANABILITY\\planability.exe", self), "大小写归一")
	}

	@Test
	fun `same name at a different path is a rival`() {
		val self = "D:\\apps\\compose\\Planability.exe"
		assertTrue(
			InstanceLock.isForeignSameName("C:\\Users\\test\\AppData\\Local\\Programs\\Planability.exe", self),
			"旧 Electron 在别处=真冲突，必须挡"
		)
	}

	@Test
	fun `unknown paths stay conservative`() {
		assertTrue(InstanceLock.isForeignSameName(null, "D:\\a\\Planability.exe"))
		assertTrue(InstanceLock.isForeignSameName("D:\\a\\Planability.exe", null))
	}
}
