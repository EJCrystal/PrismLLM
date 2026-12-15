package dev.soven.prismllm.shared.domain

interface UpstreamCredential {
    val id: String
    val name: String
    val priority: Int
    val weight: Int get() = 1
    val models: List<String>
    val enabled: Boolean

    fun supports(upstreamModel: String): Boolean

    fun isRoutable(now: Long = System.currentTimeMillis()): Boolean
}
