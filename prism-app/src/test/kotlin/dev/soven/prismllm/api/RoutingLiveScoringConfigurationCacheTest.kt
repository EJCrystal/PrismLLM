package dev.soven.prismllm.api

import dev.soven.prismllm.routing.domain.scheduling.ModelRoutingSettings
import dev.soven.prismllm.routing.readmodel.RoutingConfigurationReader
import dev.soven.prismllm.routing.readmodel.RoutingConfigurationSnapshot
import dev.soven.prismllm.routing.readmodel.UpstreamModelCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

@Tag("unit")
class RoutingLiveScoringConfigurationCacheTest {
    @Test
    fun concurrentReadersShareOneConfigurationLoad() = runBlocking {
        val cache = RoutingLiveScoringConfigurationCache(clock = { 0L })
        val configuration = configuration()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var loads = 0
        coroutineScope {
            val readers = List(32) {
                async {
                    cache.read({ 1L }) {
                        loads += 1
                        started.complete(Unit)
                        release.await()
                        configuration
                    }
                }
            }
            started.await()
            assertEquals(1, loads)
            release.complete(Unit)
            readers.awaitAll().forEach { assertSame(configuration, it) }
        }
        assertEquals(1, loads)
    }

    @Test
    fun expiryAndProviderRevisionInvalidateConfiguration() = runBlocking {
        var now = 0L
        var revision = 1L
        var loads = 0
        val cache = RoutingLiveScoringConfigurationCache(clock = { now })
        suspend fun read() = cache.read({ revision }) {
            loads += 1
            configuration()
        }
        val initial = read()
        now = 999L
        assertSame(initial, read())
        assertEquals(1, loads)
        now = 1_000L
        val refreshed = read()
        assertEquals(2, loads)
        assertSame(refreshed, read())
        revision += 1
        val changed = read()
        assertEquals(3, loads)
        assertSame(changed, read())
    }

    @Test
    fun failedRefreshIsBoundedAndDoesNotReuseStaleConfiguration() = runBlocking {
        var now = 0L
        var revision = 1L
        var failedLoads = 0
        val cache = RoutingLiveScoringConfigurationCache(clock = { now })
        val initial = configuration()
        assertSame(initial, cache.read({ revision }) { initial })
        revision += 1
        repeat(32) {
            assertNull(cache.read({ revision }) {
                failedLoads += 1
                error("database unavailable")
            })
        }
        assertEquals(1, failedLoads)
        now = 1_000L
        val recovered = configuration()
        assertSame(recovered, cache.read({ revision }) { recovered })
    }

    @Test
    fun disabledSchedulerIsCachedUntilConfigurationChanges() = runBlocking {
        var revision = 1L
        var loads = 0
        val cache = RoutingLiveScoringConfigurationCache(clock = { 0L })
        val disabled = configuration().copy(settings = ModelRoutingSettings(schedulerEnabled = false))
        repeat(32) {
            assertSame(disabled, cache.read({ revision }) {
                loads += 1
                disabled
            })
        }
        assertEquals(1, loads)
        revision += 1
        val enabled = configuration()
        assertSame(enabled, cache.read({ revision }) { enabled })
    }

    @Test
    fun configurationChangedDuringLoadCannotPopulateCache() = runBlocking {
        var revision = 1L
        val cache = RoutingLiveScoringConfigurationCache(clock = { 0L })
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coroutineScope {
            val outdated = async {
                cache.read({ revision }) {
                    started.complete(Unit)
                    release.await()
                    configuration()
                }
            }
            started.await()
            val current = configuration()
            val waiting = async { cache.read({ revision }) { current } }
            revision += 1
            release.complete(Unit)
            assertNull(outdated.await())
            assertSame(current, waiting.await())
            assertSame(current, cache.read({ revision }) { error("unexpected reload") })
        }
    }

    @Test
    fun cancelledLoadReleasesLockAndIsNotCached() = runBlocking {
        val cache = RoutingLiveScoringConfigurationCache(clock = { 0L })
        assertFailsWith<CancellationException> {
            cache.read({ 1L }) { throw CancellationException("reader left") }
        }
        val recovered = configuration()
        assertSame(recovered, cache.read({ 1L }) { recovered })
    }

    private fun configuration() = RoutingLiveScoringConfiguration(
        ModelRoutingSettings(),
        emptyMap(),
        UpstreamModelCatalog(RoutingConfigurationReader { RoutingConfigurationSnapshot(emptyList(), emptyList()) }),
    )
}
