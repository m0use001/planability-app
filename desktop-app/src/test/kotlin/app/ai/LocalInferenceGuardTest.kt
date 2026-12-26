package app.ai

import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * 本地通道构造期 SSRF 门（agentA 12-12 assign#1）：
 * 本地推理通道只收 http + 回环/私网——误配公网地址或 https 会在**构造期**被拒（IllegalArgumentException），
 * 不留到首次请求才发现；回环地址必须放行（llama-server 常态）。
 */
class LocalInferenceGuardTest {

	@Test
	fun `loopback base url constructs`() {
		LocalInferenceClient("http://127.0.0.1:8081/v1")
		LocalInferenceClient("http://192.168.1.5:8080/v1")
	}

	@Test
	fun `public or https base url fails at construction`() {
		assertFailsWith<IllegalArgumentException> { LocalInferenceClient("https://example.com/v1") }
		assertFailsWith<IllegalArgumentException> { LocalInferenceClient("http://8.8.8.8/v1") }
	}
}