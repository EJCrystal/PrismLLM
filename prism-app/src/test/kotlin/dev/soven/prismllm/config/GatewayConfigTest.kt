package dev.soven.prismllm.config

import org.junit.jupiter.api.Tag
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("unit")
class GatewayConfigTest {
    private val requiredEnv = mapOf(
        "GATEWAY_MASTER_KEY" to Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
        "ADMIN_PASSWORD" to "test-password",
    )


    @Test
    fun persistentTotalTimeoutIsOptInAndCannotOverflowNanos() {
        val key = "PERSISTENT_TOTAL_TIMEOUT_MS"
        assertNull(GatewayConfig.fromEnv(requiredEnv).persistentTotalTimeoutMs)
        assertNull(GatewayConfig.fromEnv(requiredEnv + (key to "")).persistentTotalTimeoutMs)
        val custom = GatewayConfig.fromEnv(requiredEnv + (key to "86400000"))
        assertEquals(86_400_000L, custom.persistentTotalTimeoutMs)
        assertEquals(600_000L, custom.totalTimeoutMs)
        for (value in listOf("0", "-1", "invalid", Long.MAX_VALUE.toString())) {
            assertFailsWith<IllegalArgumentException> { GatewayConfig.fromEnv(requiredEnv + (key to value)) }
        }
    }

    @Test
    fun keyOutcomeWaitIsBounded() {
        assertEquals(150L, GatewayConfig.fromEnv(requiredEnv).keyOutcomeWaitMs)
        assertEquals(0L, GatewayConfig.fromEnv(requiredEnv + ("KEY_OUTCOME_WAIT_MS" to "0")).keyOutcomeWaitMs)
        assertFailsWith<IllegalArgumentException> { GatewayConfig.fromEnv(requiredEnv + ("KEY_OUTCOME_WAIT_MS" to "5001")) }
    }

    @Test
    fun webSocketConnectionLimitsArePositiveAndBounded() {
        val global = "RESPONSES_WS_MAX_CONNECTIONS"
        val perKey = "RESPONSES_WS_MAX_CONNECTIONS_PER_KEY"
        val defaults = GatewayConfig.fromEnv(requiredEnv)
        assertEquals(128, defaults.responsesWsMaxConnections)
        assertEquals(8, defaults.responsesWsMaxConnectionsPerKey)
        val custom = GatewayConfig.fromEnv(requiredEnv + mapOf(global to "12", perKey to "2"))
        assertEquals(12, custom.responsesWsMaxConnections)
        assertEquals(2, custom.responsesWsMaxConnectionsPerKey)
        for (name in listOf(global, perKey)) {
            for (invalid in listOf("0", "-1", "100001", "4294967297")) {
                assertFailsWith<IllegalArgumentException> { GatewayConfig.fromEnv(requiredEnv + (name to invalid)) }
            }
        }
    }

    @Test
    fun channelProxyAllowlistIsNotConfiguredThroughAnEnvironmentVariable() {
        val config = GatewayConfig.fromEnv(requiredEnv + mapOf(
            "CHANNEL_PROXY_ALLOWED_HOSTS" to "http://proxy.example:7897",
        ))
        val expected = GatewayConfig.fromEnv(requiredEnv)
        assertEquals(expected, config.copy(masterKey = expected.masterKey))
    }

    @Test
    fun databasePoolSizeValidatesBounds() {
        assertEquals(10, GatewayConfig.fromEnv(requiredEnv).databasePoolSize)
        for (size in listOf(1, 1024)) {
            assertEquals(size, GatewayConfig.fromEnv(requiredEnv + ("DATABASE_POOL_SIZE" to size.toString())).databasePoolSize)
        }
        assertFailsWith<IllegalStateException> { GatewayConfig.fromEnv(requiredEnv + ("DATABASE_POOL_SIZE" to "abc")) }
        for (value in listOf("0", "-1", "1025", "4294967297")) {
            assertFailsWith<IllegalArgumentException> { GatewayConfig.fromEnv(requiredEnv + ("DATABASE_POOL_SIZE" to value)) }
        }
    }

    @Test
    fun responseLimitsRejectOverflowAndZero() {
        for (key in listOf("SSE_LINE_LIMIT_BYTES", "SSE_PREFIX_LIMIT_BYTES", "UPSTREAM_BODY_LIMIT_BYTES")) {
            for (invalid in listOf("0", "-1", "4294967297")) {
                assertFailsWith<IllegalArgumentException> { GatewayConfig.fromEnv(requiredEnv + (key to invalid)) }
            }
        }
        assertEquals(128, GatewayConfig.fromEnv(requiredEnv + ("SSE_PREFIX_LIMIT_BYTES" to "128")).ssePrefixLimitBytes)
    }

    @Test
    fun connectionTimeoutDefaultsToThirtySeconds() {
        assertEquals(30_000L, GatewayConfig.fromEnv(requiredEnv).connectTimeoutMs)
    }

    @Test
    fun routingAffinityDefaultsToEnabledWithFifteenMinuteStickiness() {
        val affinity = GatewayConfig.fromEnv(requiredEnv).routingAffinity

        assertTrue(affinity.enabled)
        assertEquals(900_000L, affinity.ttlMs)
        assertEquals(20_000, affinity.maxEntries)
    }

    @Test
    fun routingAffinityCanBeDisabledAndValidatesBounds() {
        val disabled = GatewayConfig.fromEnv(requiredEnv + mapOf(
            "ROUTING_AFFINITY_ENABLED" to "false",
            "ROUTING_AFFINITY_TTL_MS" to "60000",
            "ROUTING_AFFINITY_MAX_ENTRIES" to "500",
        )).routingAffinity
        assertFalse(disabled.enabled)
        assertEquals(60_000L, disabled.ttlMs)
        assertEquals(500, disabled.maxEntries)

        assertFailsWith<IllegalArgumentException> {
            GatewayConfig.fromEnv(requiredEnv + ("ROUTING_AFFINITY_TTL_MS" to "999"))
        }
        assertFailsWith<IllegalArgumentException> {
            GatewayConfig.fromEnv(requiredEnv + ("ROUTING_AFFINITY_MAX_ENTRIES" to "99"))
        }
    }

    @Test
    fun connectionTimeoutCanBeOverridden() {
        val config = GatewayConfig.fromEnv(requiredEnv + ("CONNECT_TIMEOUT_MS" to "60000"))

        assertEquals(60_000L, config.connectTimeoutMs)
    }

    @Test
    fun blankConnectionTimeoutUsesDefault() {
        val config = GatewayConfig.fromEnv(requiredEnv + ("CONNECT_TIMEOUT_MS" to " "))

        assertEquals(30_000L, config.connectTimeoutMs)
    }

    @Test
    fun healthThresholdsUseTheirOwnDefaultsAndStayIndependentOfCooldown() {
        val defaults = GatewayConfig.fromEnv(requiredEnv)

        assertEquals(10_000L, defaults.cooldown.ttftSlowThresholdMs)
        assertEquals(30_000L, defaults.health.slowFirstTokenMs)
        assertEquals(10_000L, defaults.health.slowP50FirstTokenMs)

        // 只调冷却是冷却的事，大盘阈值不跟着漂。
        val cooldownOnly = GatewayConfig.fromEnv(requiredEnv + ("TTFT_SLOW_THRESHOLD_MS" to "4000"))
        assertEquals(4_000L, cooldownOnly.cooldown.ttftSlowThresholdMs)
        assertEquals(30_000L, cooldownOnly.health.slowFirstTokenMs)
        assertEquals(10_000L, cooldownOnly.health.slowP50FirstTokenMs)

        val healthOnly = GatewayConfig.fromEnv(
            requiredEnv + mapOf(
                "TTFT_SLOW_THRESHOLD_MS" to "10000",
                "HEALTH_SLOW_FIRST_TOKEN_MS" to "30000",
                "HEALTH_SLOW_P50_FIRST_TOKEN_MS" to "8000",
            ),
        )
        assertEquals(10_000L, healthOnly.cooldown.ttftSlowThresholdMs)
        assertEquals(30_000L, healthOnly.health.slowFirstTokenMs)
        assertEquals(8_000L, healthOnly.health.slowP50FirstTokenMs)
    }

    @Test
    fun healthP50DefaultNeverExceedsTheP95Threshold() {
        val config = GatewayConfig.fromEnv(requiredEnv + ("HEALTH_SLOW_FIRST_TOKEN_MS" to "3000"))

        assertEquals(3_000L, config.health.slowFirstTokenMs)
        assertEquals(3_000L, config.health.slowP50FirstTokenMs)
    }

    @Test
    fun healthThresholdsRejectOutOfRangeAndInvertedValues() {
        assertFailsWith<IllegalArgumentException> {
            GatewayConfig.fromEnv(requiredEnv + ("HEALTH_SLOW_FIRST_TOKEN_MS" to "50"))
        }
        assertFailsWith<IllegalArgumentException> {
            GatewayConfig.fromEnv(requiredEnv + ("HEALTH_SLOW_P50_FIRST_TOKEN_MS" to "50"))
        }
        assertFailsWith<IllegalArgumentException> {
            GatewayConfig.fromEnv(
                requiredEnv + mapOf(
                    "HEALTH_SLOW_FIRST_TOKEN_MS" to "5000",
                    "HEALTH_SLOW_P50_FIRST_TOKEN_MS" to "6000",
                ),
            )
        }
    }

    @Test
    fun trustedProxyNetworksCanBeConfiguredAsIpv4AndIpv6Cidrs() {
        val config = GatewayConfig.fromEnv(
            requiredEnv + ("TRUSTED_PROXY_CIDRS" to "172.19.0.0/16, 2001:db8:1234::/48"),
        )

        assertTrue(config.trustedProxyNetworks.any { it.contains("172.19.4.8") })
        assertFalse(config.trustedProxyNetworks.any { it.contains("172.20.4.8") })
        assertTrue(config.trustedProxyNetworks.any { it.contains("2001:db8:1234::5") })
        assertFalse(config.trustedProxyNetworks.any { it.contains("2001:db8:5678::5") })
    }

    @Test
    fun iqJudgeTimeoutDefaultsTo60Seconds() {
        val config = GatewayConfig.fromEnv(requiredEnv)

        assertEquals(60_000L, config.iqJudgeTimeoutMs)
    }

    @Test
    fun iqTestTimeoutIsUnsetByDefaultSoBenchmarksKeepTheirOwnValues() {
        val config = GatewayConfig.fromEnv(requiredEnv)

        assertNull(config.iqTestTimeoutMs)
    }

    @Test
    fun iqTestTimeoutCanBeOverriddenAndRejectsOutOfRangeValues() {
        val config = GatewayConfig.fromEnv(requiredEnv + ("IQ_TEST_TIMEOUT_MS" to "240000"))

        assertEquals(240_000L, config.iqTestTimeoutMs)

        assertFailsWith<IllegalArgumentException> {
            GatewayConfig.fromEnv(requiredEnv + ("IQ_TEST_TIMEOUT_MS" to "500"))
        }
        assertFailsWith<IllegalArgumentException> {
            GatewayConfig.fromEnv(requiredEnv + ("IQ_TEST_TIMEOUT_MS" to "600001"))
        }
        // 非法整数与其它数值环境变量一样由 error() 抛出。
        assertFailsWith<IllegalStateException> {
            GatewayConfig.fromEnv(requiredEnv + ("IQ_TEST_TIMEOUT_MS" to "abc"))
        }
    }

    @Test
    fun blankIqTestTimeoutKeepsPerBenchmarkDefaults() {
        val config = GatewayConfig.fromEnv(requiredEnv + ("IQ_TEST_TIMEOUT_MS" to " "))

        assertNull(config.iqTestTimeoutMs)
    }

    @Test
    fun trustedProxyNetworkNormalizesIpv4MappedIpv6Prefixes() {
        val config = GatewayConfig.fromEnv(
            requiredEnv + ("TRUSTED_PROXY_CIDRS" to "::ffff:192.0.2.0/120"),
        )

        assertTrue(config.trustedProxyNetworks.single().contains("192.0.2.255"))
        assertTrue(config.trustedProxyNetworks.single().contains("::ffff:192.0.2.255"))
        assertFalse(config.trustedProxyNetworks.single().contains("192.0.3.0"))
        assertFailsWith<IllegalArgumentException> {
            TrustedProxyNetwork.parse("::ffff:192.0.2.0/95")
        }
    }

    @Test
    fun webSearchIsDisabledWithoutAKey() {
        assertFalse(GatewayConfig.fromEnv(requiredEnv).webSearch.enabled)
    }

    @Test
    fun webSearchApiKeyEnablesTavilyByDefault() {
        val config = GatewayConfig.fromEnv(requiredEnv + ("WEB_SEARCH_API_KEY" to "tvly-test"))

        assertTrue(config.webSearch.enabled)
        assertEquals("tavily", config.webSearch.provider)
    }

    @Test
    fun searxngRequiresABaseUrl() {
        assertFailsWith<IllegalArgumentException> {
            GatewayConfig.fromEnv(
                requiredEnv + mapOf(
                    "WEB_SEARCH_ENABLED" to "true",
                    "WEB_SEARCH_PROVIDER" to "searxng",
                ),
            )
        }
    }

    @Test
    fun keyBearingSearchBackendsRequireHttps() {
        assertFailsWith<IllegalArgumentException> {
            GatewayConfig.fromEnv(
                requiredEnv + mapOf(
                    "WEB_SEARCH_ENABLED" to "true",
                    "WEB_SEARCH_PROVIDER" to "tavily",
                    "WEB_SEARCH_API_KEY" to "tvly-test",
                    "WEB_SEARCH_BASE_URL" to "http://search.example.com",
                ),
            )
        }

        val local = GatewayConfig.fromEnv(
            requiredEnv + mapOf(
                "WEB_SEARCH_ENABLED" to "true",
                "WEB_SEARCH_PROVIDER" to "tavily",
                "WEB_SEARCH_API_KEY" to "tvly-test",
                "WEB_SEARCH_BASE_URL" to "http://127.0.0.1:8080",
            ),
        )
        assertEquals("http://127.0.0.1:8080", local.webSearch.baseUrl)
    }

    @Test
    fun iqAndFingerprintTestsDefaultEnabledAndRejectInvalidFlags() {
        val defaults = GatewayConfig.fromEnv(requiredEnv)
        assertTrue(defaults.iqTestEnabled)
        assertTrue(defaults.fingerprintEnabled)

        val disabled = GatewayConfig.fromEnv(
            requiredEnv + mapOf(
                "IQ_TEST_ENABLED" to "false",
                "FINGERPRINT_ENABLED" to "false",
            ),
        )
        assertFalse(disabled.iqTestEnabled)
        assertFalse(disabled.fingerprintEnabled)

        assertFailsWith<IllegalStateException> {
            GatewayConfig.fromEnv(requiredEnv + ("IQ_TEST_ENABLED" to "yes"))
        }
        assertFailsWith<IllegalStateException> {
            GatewayConfig.fromEnv(requiredEnv + ("FINGERPRINT_ENABLED" to "no"))
        }
    }
}
