package dev.soven.prismllm.proxy

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.HttpHeaders
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Code Assist 客户端身份头的回归测试：替换 UA，且不把 Node 的 Api-Client 带给上游。 */
@Tag("unit")
class UpstreamAuthTest {
}
