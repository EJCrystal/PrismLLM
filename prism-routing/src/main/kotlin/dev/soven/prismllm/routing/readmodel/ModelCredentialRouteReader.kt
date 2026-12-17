package dev.soven.prismllm.routing.readmodel

import dev.soven.prismllm.routing.domain.candidate.ModelRouteMode

enum class CredentialRouteType(val value: String) {
    STATIC("static"),
    ;

    companion object {
        fun fromValue(value: String): CredentialRouteType? = entries.firstOrNull { it.value == value }
    }
}

/** Where the effective entries came from; used by the admin detail view and audit. */
enum class ModelRouteSource(val value: String) {
    MANUAL("manual"),
    AUTO("auto"),
    RULE("rule"),
    FALLBACK("fallback"),
}

/** 模型路由中可持久化的凭据身份；上游模型变体由目录在读取时展开。 */
data class CredentialRouteIdentity(
    val channelId: String,
    val credentialType: CredentialRouteType,
    val credentialId: String,
)

/** entries 的顺序即管理员保存的尝试顺序；已配置的空列表不回退到其它凭据。 */
data class ModelCredentialRouteSnapshot(
    val modelId: String,
    val revision: Long,
    val entries: List<CredentialRouteIdentity>,
    val configured: Boolean = true,
    val mode: ModelRouteMode = ModelRouteMode.MANUAL,
    val source: ModelRouteSource = ModelRouteSource.MANUAL,
)

/** Effective routing result; the fingerprint changes when the resolved credential order changes. */
data class ResolvedModelRouteSnapshot(
    val modelId: String,
    val routeFingerprint: Long,
    val entries: List<CredentialRouteIdentity>,
    val configured: Boolean,
    val mode: ModelRouteMode,
    val source: ModelRouteSource,
)

/** 应用组合根提供的只读端口；routing 不依赖跨上下文持久化实现。 */
interface ModelCredentialRouteReader {
    suspend fun find(modelId: String): ModelCredentialRouteSnapshot?
    suspend fun list(): List<ModelCredentialRouteSnapshot>
}
