package dev.soven.prismllm.routing.domain.candidate

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyState
import dev.soven.prismllm.shared.domain.UpstreamCredential
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 验证路由本地授权身份与模式语义；真实目录及候选效果由应用集成测试覆盖。 */
class RoutingAccessScopeTest {
    @Test
    fun `credential identity requires the selected channel as well as key ID`() {
        val scope = RoutingAccessScope(allowedChannelKeys = setOf(RoutingAllowedChannelKey("A", "shared-key")))
        assertTrue(scope.allowsCredential("A", staticKey("A", "shared-key")))
        assertFalse(scope.allowsCredential("B", staticKey("B", "shared-key")))
        assertFalse(scope.allowsCredential("A", staticKey("A", "other-key")))
    }

    @Test
    fun `multiple selections form union while channel and key dimensions intersect`() {
        val scope = RoutingAccessScope(allowedChannelIds = setOf("A", "B"), allowedChannelKeys = setOf(
            RoutingAllowedChannelKey("A", "one"), RoutingAllowedChannelKey("B", "two"), RoutingAllowedChannelKey("C", "three"),
        ))
        assertTrue(scope.allowsCredential("A", staticKey("A", "one")))
        assertTrue(scope.allowsCredential("B", staticKey("B", "two")))
        assertFalse(scope.allowsCredential("C", staticKey("C", "three")))
        assertFalse(scope.allowsCredential("A", staticKey("A", "two")))
    }



    @Test
    fun `configured disabled key stays authorized independently of availability`() {
        val key = staticKey("A", "disabled").copy(state = ChannelKeyState.AUTO_PERMANENT)
        assertFalse(key.isRoutable(100))
        assertTrue(RoutingAccessScope(allowedChannelKeys = setOf(RoutingAllowedChannelKey("A", "disabled")))
            .allowsCredential("A", key))
    }

    @Test
    fun `empty dimensions deny while null remains unrestricted and model IDs match exactly`() {
        val key = staticKey("A", "one")
        assertTrue(RoutingAccessScope().allowsModel("PublicModel"))
        assertTrue(RoutingAccessScope().allowsCredential("A", key))
        assertFalse(RoutingAccessScope(allowedChannelIds = emptySet()).allowsCredential("A", key))
        assertFalse(RoutingAccessScope(allowedChannelKeys = emptySet()).allowsCredential("A", key))
        assertFalse(RoutingAccessScope(allowedModelIds = emptySet()).allowsModel("PublicModel"))
        val scope = RoutingAccessScope(allowedModelIds = setOf("PublicModel", "second"))
        assertTrue(scope.allowsModel("PublicModel"))
        assertTrue(scope.allowsModel("second"))
        assertFalse(scope.allowsModel("publicmodel"))
        assertFalse(scope.allowsModel("raw-upstream"))
        assertFalse(RoutingAccessScope(allowedModelIds = setOf("*")).allowsModel("PublicModel"))
    }

    @Test
    fun `denylist preserves exact model identity and intersects with a different whitelist dimension`() {
        val scope = RoutingAccessScope(allowedChannelIds = setOf("A"), deniedModelIds = setOf("Model-A"))
        assertFalse(scope.allowsModel("Model-A"))
        assertTrue(scope.allowsModel("model-a"))
        assertTrue(scope.allowsModel("new-model"))
        assertFalse(scope.allowsCredential("B", staticKey("B", "one")))
        assertTrue(scope.allowsCredential("A", staticKey("A", "one")))
        val empty = RoutingAccessScope(deniedChannelIds = emptySet(), deniedChannelKeys = emptySet(), deniedModelIds = emptySet())
        assertTrue(empty.isUnrestricted)
        assertTrue(empty.allowsModel("new-model"))
        assertTrue(empty.allowsCredential("A", staticKey("A", "one")))
    }

    /** 创建不依赖数据库的真实静态渠道密钥记录。 */
    private fun staticKey(channelId: String, id: String): ChannelKeyRecord = ChannelKeyRecord(
        id = id, channelId = channelId, name = id, credentialCiphertext = "cipher", credentialNonce = "nonce",
        credentialKeyVersion = 1, state = ChannelKeyState.ACTIVE, priority = 0, models = listOf("raw-upstream"),
        createdAt = 0, updatedAt = 0,
    )

}
