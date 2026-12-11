package dev.soven.prismllm.proxy

import dev.soven.prismllm.shared.error.GatewayError
import dev.soven.prismllm.shared.domain.UpstreamCredential
import dev.soven.prismllm.shared.domain.KeyCredentialResolver
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException

internal suspend fun resolveSavedCredential(credentials: KeyCredentialResolver, credential: UpstreamCredential): String =
    try {
        credentials.resolveCredential(credential)
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Throwable) {
        if (cause is VirtualMachineError) throw cause
        throw GatewayError(
            HttpStatusCode.BadGateway,
            "upstream_credential_invalid",
            "渠道凭据无法解密",
            retryable = false,
        )
    }
