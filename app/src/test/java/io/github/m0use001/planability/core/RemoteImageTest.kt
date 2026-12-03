package io.github.m0use001.planability.core

import org.junit.Assert.assertThrows
import org.junit.Test

/** RemoteImage 的 SSRF 闸：host 解析成 IP 后仍必须是公网（字面 IP 用例不打真网、不做 DNS）。 */
class RemoteImageTest {

    private fun rejected(url: String) {
        assertThrows(IllegalArgumentException::class.java) { RemoteImage.requirePublicHost(url) }
    }

    @Test
    fun loopbackAndPrivateAreRejected() {
        rejected("http://127.0.0.1:8081/a.png")
        rejected("http://[::1]/a.png")
        rejected("http://192.168.1.1/a.png")
        rejected("http://10.0.0.2/a.png")
        rejected("http://172.16.3.4/a.png")
        rejected("http://169.254.1.1/a.png")
    }

    @Test
    fun publicLiteralIpPasses() {
        // 字面公网 IP：getAllByName 不做 DNS，纯本地判定
        RemoteImage.requirePublicHost("https://93.184.216.34/a.png")
    }

    @Test
    fun literalGateStillRequired() {
        // 第一道字面闸：非 http/https、localhost、十进制 IP 等直接拒
        assert(!SafeUrl.isAllowed("file:///sdcard/a.png"))
        assert(!SafeUrl.isAllowed("http://localhost:8081/a.png"))
        assert(!SafeUrl.isAllowed("http://2130706433/a.png"))
        assert(SafeUrl.isAllowed("https://example.com/a.png"))
    }
}
