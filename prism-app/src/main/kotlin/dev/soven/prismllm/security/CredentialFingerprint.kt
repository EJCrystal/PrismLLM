package dev.soven.prismllm.security

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.shared.crypto.credentialFingerprint

fun ChannelKeyRecord.credentialFingerprint(): String =
    credentialFingerprint(credentialCiphertext, credentialNonce, credentialKeyVersion)
