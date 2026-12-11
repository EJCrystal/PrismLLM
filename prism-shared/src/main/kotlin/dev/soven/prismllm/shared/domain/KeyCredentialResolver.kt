package dev.soven.prismllm.shared.domain

fun interface KeyCredentialResolver {
    suspend fun resolveCredential(credential: UpstreamCredential): String
}
