package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.channel.domain.key.ChannelKeyDailyLease
import dev.soven.prismllm.channel.domain.key.KeyAttemptSignal
import dev.soven.prismllm.channel.persistence.KeyProbeLease
import dev.soven.prismllm.pricing.domain.PricingMode
import dev.soven.prismllm.pricing.persistence.PricingTierCodec
import dev.soven.prismllm.proxy.ChannelQuotaCharge
import dev.soven.prismllm.requestlog.domain.RequestLogRecord
import dev.soven.prismllm.requestlog.infra.UpstreamAttemptCodec
import dev.soven.prismllm.shared.crypto.CredentialCipher
import dev.soven.prismllm.shared.domain.FailureStage
import dev.soven.prismllm.shared.domain.GatewayProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory
import java.io.IOException
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.ConcurrentSkipListSet

internal class DurableWriteOutbox(masterKey: ByteArray, private val directory: Path) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val cipher = CredentialCipher(masterKey)
    private val replayMutex = Mutex()
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val events = ConcurrentSkipListMap<String, DurableWritePayload>()
    private val wakeup = Channel<Unit>(Channel.CONFLATED)
    private val lockChannel: FileChannel
    private val directoryLock: FileLock
    private var worker: Job? = null
    private var sequence = 0L
    @Volatile private var closed = false
    private val reserve = directory.resolve(".wal-reserve")
    private val awaitingSync = ConcurrentSkipListSet<String>()
    @Volatile private var writable = false

    /** 读取缓存的存储状态；文件系统探测只在后台刷新，不在请求或健康检查线程执行。 */
    val storageReady: Boolean
        get() = !closed && writable

    init {
        val created = !Files.exists(directory, LinkOption.NOFOLLOW_LINKS)
        Files.createDirectories(directory)
        require(!Files.isSymbolicLink(directory)) { "Compensation directory must not be a symbolic link" }
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"))
        if (created) directory.toAbsolutePath().parent?.let { parent -> forceDirectory(parent) }
        val lockFile = directory.resolve(".lock")
        require(!Files.isSymbolicLink(lockFile)) { "Compensation lock must not be a symbolic link" }
        lockChannel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        Files.setPosixFilePermissions(lockFile, PosixFilePermissions.fromString("rw-------"))
        try {
            directoryLock = checkNotNull(lockChannel.tryLock()) { "Compensation directory is already in use" }
            Files.newDirectoryStream(directory, ".pending-*.tmp").use { paths ->
                paths.filter { file ->
                    PENDING_FILE.matches(file.fileName.toString()) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                }.forEach { Files.delete(it) }
            }
            Files.list(directory).use { paths ->
                paths.filter { it.fileName.toString().endsWith(".event") }.sorted().forEach { file ->
                    require(!Files.isSymbolicLink(file)) { "Compensation event must not be a symbolic link" }
                    val envelope = json.decodeFromString<EncryptedOutboxEvent>(Files.readString(file))
                    require(envelope.version == 1) { "Unsupported compensation format" }
                    val plaintext = cipher.decrypt(envelope.ciphertext, envelope.nonce, envelope.id.toByteArray(Charsets.UTF_8))
                    val payload = json.decodeFromString<DurableWritePayload>(plaintext)
                    require(payload.id == envelope.id && file.fileName.toString().endsWith("-" + payload.id + ".event"))
                    sequence = maxOf(sequence, file.fileName.toString().substringBefore('-').toLong())
                    events[file.fileName.toString()] = payload
                }
            }
            forceDirectory(directory)
            refreshStorage()
        } catch (cause: Exception) {
            lockChannel.close()
            throw cause
        }
    }

    private fun hasReserve(): Boolean =
        Files.isRegularFile(reserve, LinkOption.NOFOLLOW_LINKS) && reserve.toFile().length() == RESERVE_BYTES.toLong()

    @Synchronized
    private fun refreshStorage() {
        if (closed) return
        if (writable) {
            refreshHealthyStorage()
            return
        }
        try {
            val iterator = awaitingSync.iterator()
            while (iterator.hasNext()) {
                val filename = iterator.next()
                val target = directory.resolve(filename)
                if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) persist(target, events.getValue(filename))
                forceDirectory(directory)
                iterator.remove()
            }
            val reserved = hasReserve()
            val required = MIN_FREE_BYTES + if (reserved) 0 else RESERVE_BYTES
            if (directory.toFile().usableSpace < required) return
            if (reserved) {
                withSyncedFile(byteArrayOf(1)) { forceDirectory(directory) }
            } else {
                withSyncedFile(ByteArray(RESERVE_BYTES)) { temp -> Files.move(temp, reserve, StandardCopyOption.ATOMIC_MOVE) }
            }
            forceDirectory(directory)
            writable = true
        } catch (cause: IOException) {
            writable = false
        }
    }

    /** 健康状态下只做轻量元数据探测；写入权限由 append 失败触发恢复流程重新验证。 */
    private fun refreshHealthyStorage() {
        try {
            if (directory.toFile().usableSpace < MIN_FREE_BYTES || !hasReserve()) writable = false
        } catch (cause: IOException) {
            writable = false
        }
    }

    @Synchronized
    fun append(payload: DurableWritePayload): String {
        check(!closed) { "Compensation writer is closed" }
        val id = payload.id
        require(UUID.fromString(id).toString() == id) { "Invalid compensation event ID" }
        sequence = maxOf(sequence + 1, System.currentTimeMillis())
        val filename = sequence.toString().padStart(20, '0') + "-" + id + ".event"
        val target = directory.resolve(filename)
        try {
            try {
                persist(target, payload)
            } catch (cause: IOException) {
                writable = false
                if (!Files.notExists(target) || !Files.deleteIfExists(reserve)) throw cause
                logger.warn("Compensation storage degraded, using emergency reserve for event={}", id)
                persist(target, payload)
            }
            forceDirectory(directory)
        } catch (cause: IOException) {
            writable = false
            awaitingSync.add(filename)
            logger.error("Compensation event not confirmed on disk, pending retry event={}, kind={}", id, payload.kind)
            throw cause
        } finally {
            events[filename] = payload
            wakeup.trySend(Unit)
        }
        return id
    }

    private fun persist(target: Path, payload: DurableWritePayload) {
        val encrypted = cipher.encrypt(json.encodeToString(payload), payload.id.toByteArray(Charsets.UTF_8))
        val envelope = EncryptedOutboxEvent(payload.id, encrypted.nonce, encrypted.ciphertext)
        withSyncedFile(json.encodeToString(envelope).toByteArray()) { temp ->
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE)
        }
    }

    private fun withSyncedFile(bytes: ByteArray, publish: (Path) -> Unit) {
        val temp = Files.createTempFile(directory, ".pending-", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        try {
            FileChannel.open(temp, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            publish(temp)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    @Synchronized
    private fun acknowledge(filename: String) {
        val removed = Files.deleteIfExists(directory.resolve(filename))
        if (removed || filename !in awaitingSync) forceDirectory(directory)
        awaitingSync.remove(filename)
        events.remove(filename)
    }

    fun requestPayload(
        record: RequestLogRecord,
        clientKeyId: String?,
        period: Long?,
        tokens: Long,
        usdCost: BigDecimal,
        channelQuotaLease: ChannelKeyDailyLease? = null,
        clientKeyRevision: Long = 0,
        channelQuotaCharges: List<ChannelQuotaCharge> = emptyList(),
    ) =
        DurableWritePayload(
            kind = "request", quotaReceiptId = UUID.randomUUID().toString(),
            logReceiptId = UUID.randomUUID().toString(), clientKeyId = clientKeyId, period = period,
            tokens = tokens, usdCost = usdCost.toPlainString(), requestLog = DurableRequestLog.from(record),
            channelQuotaChannelId = channelQuotaLease?.takeIf { channelQuotaCharges.isEmpty() }?.channelId,
            channelQuotaKeyId = channelQuotaLease?.takeIf { channelQuotaCharges.isEmpty() }?.channelKeyId,
            channelQuotaPeriod = channelQuotaLease?.takeIf { channelQuotaCharges.isEmpty() }?.period,
            channelQuotaRevision = channelQuotaLease?.takeIf { channelQuotaCharges.isEmpty() }?.resetRevision ?: 0,
            channelQuotaReceiptId = channelQuotaLease?.takeIf { channelQuotaCharges.isEmpty() }
                ?.let { UUID.randomUUID().toString() },
            channelQuotaCharges = channelQuotaCharges.map { charge ->
                DurableChannelQuotaCharge(
                    channelId = charge.lease.channelId,
                    channelKeyId = charge.lease.channelKeyId,
                    period = charge.lease.period,
                    resetRevision = charge.lease.resetRevision,
                    receiptId = UUID.randomUUID().toString(),
                    tokens = charge.tokens,
                    usdCost = charge.cost.toPlainString(),
                )
            },
            quotaRevision = clientKeyRevision,
        )

    fun appendRequest(
        record: RequestLogRecord,
        clientKeyId: String?,
        period: Long?,
        tokens: Long,
        usdCost: BigDecimal,
        channelQuotaLease: ChannelKeyDailyLease? = null,
        clientKeyRevision: Long = 0,
        channelQuotaCharges: List<ChannelQuotaCharge> = emptyList(),
    ) = requestPayload(
        record, clientKeyId, period, tokens, usdCost, channelQuotaLease, clientKeyRevision, channelQuotaCharges,
    ).also { append(it) }

    fun outcomePayload(key: ChannelKeyRecord, signal: KeyAttemptSignal, requestId: String, probeLease: KeyProbeLease?) =
        DurableWritePayload(
            kind = "outcome", outcomeReceiptId = UUID.randomUUID().toString(),
            channelId = key.channelId, keyId = key.id, expectedStateVersion = probeLease?.stateVersion ?: key.stateVersion,
            requestId = requestId, probeKeyId = probeLease?.keyId, probeChannelId = probeLease?.channelId,
            probeStateVersion = probeLease?.stateVersion, probeUntil = probeLease?.probeUntil,
            signalType = when (signal) {
                KeyAttemptSignal.Success -> "success"
                KeyAttemptSignal.Ignored -> "ignored"
                is KeyAttemptSignal.UpstreamResponse -> "response"
                is KeyAttemptSignal.TransportFailure -> "transport"
            },
            httpStatus = (signal as? KeyAttemptSignal.UpstreamResponse)?.statusCode,
            responseBody = (signal as? KeyAttemptSignal.UpstreamResponse)?.errorBody,
            upstreamCode = (signal as? KeyAttemptSignal.UpstreamResponse)?.upstreamCode,
            signalMessage = (signal as? KeyAttemptSignal.TransportFailure)?.message,
        )

    fun appendOutcome(key: ChannelKeyRecord, signal: KeyAttemptSignal, requestId: String, probeLease: KeyProbeLease?) =
        outcomePayload(key, signal, requestId, probeLease).also { append(it) }

    suspend fun replay(handler: suspend (DurableWritePayload) -> Unit) = replayMutex.withLock {
        if (closed) return@withLock
        val blockedKeys = mutableSetOf<String>()
        for ((filename, payload) in events.entries.toList()) {
            if (payload.kind == "outcome" && payload.keyId in blockedKeys) continue
            try {
                handler(payload)
                acknowledge(filename)
            } catch (cause: DurableWriteDeferredException) {
                if (payload.kind == "outcome") payload.keyId?.let(blockedKeys::add)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                if (payload.kind == "outcome") payload.keyId?.let(blockedKeys::add)
                logger.warn("durable write remains pending event={}, kind={}, exceptionType={}", payload.id, payload.kind, cause.javaClass.simpleName)
                val databaseFailure = generateSequence<Throwable>(cause) { it.cause }
                    .filterIsInstance<java.sql.SQLException>().any {
                        it.sqlState?.let { state -> state.startsWith("08") || state == "57P01" } == true
                    }
                if (databaseFailure) break
            }
        }
    }

    fun start(scope: CoroutineScope, available: suspend () -> Boolean, handler: suspend (DurableWritePayload) -> Unit) {
        check(worker == null) { "Compensation worker already started" }
        worker = scope.launch {
            while (isActive) {
                refreshStorage()
                if (available()) replay(handler)
                withTimeoutOrNull(1_000) { wakeup.receive() }
            }
        }
    }

    fun pendingQuotaEvents(clientKeyId: String, resetRevision: Long, period: Long): List<DurableWritePayload> =
        events.values.filter { it.hasPendingQuotaFor(clientKeyId, resetRevision, period) }

    fun hasPendingQuota(clientKeyId: String, resetRevision: Long, period: Long): Boolean =
        events.values.any { it.hasPendingQuotaFor(clientKeyId, resetRevision, period) }

    private fun DurableWritePayload.hasPendingQuotaFor(clientKeyId: String, resetRevision: Long, period: Long): Boolean =
        kind == "request" && this.clientKeyId == clientKeyId && this.quotaRevision == resetRevision && this.period == period &&
            (tokens > 0 || usdCost.toBigDecimal().signum() > 0)

    fun pendingChannelQuotaEvents(channelKeyId: String, resetRevision: Long, period: Long): List<DurableWritePayload> =
        events.values.filter { it.hasPendingChannelQuotaFor(channelKeyId, resetRevision, period) }

    private fun DurableWritePayload.hasPendingChannelQuotaFor(channelKeyId: String, resetRevision: Long, period: Long): Boolean =
        kind == "request" && if (channelQuotaCharges.isNotEmpty()) {
            channelQuotaCharges.any {
                it.channelKeyId == channelKeyId && it.resetRevision == resetRevision && it.period == period &&
                    (it.tokens > 0 || it.usdCost.toBigDecimal().signum() > 0)
            }
        } else {
            channelQuotaKeyId == channelKeyId && channelQuotaRevision == resetRevision && channelQuotaPeriod == period &&
                (tokens > 0 || usdCost.toBigDecimal().signum() > 0)
        }

    fun hasPendingOutcome(keyId: String): Boolean = events.values.any { it.kind == "outcome" && it.keyId == keyId }
    fun pendingCount(): Int = events.size
    fun unpersistedCount(): Int = awaitingSync.size
    fun isPending(eventId: String): Boolean = events.values.any { it.id == eventId }
    fun isUnpersisted(eventId: String): Boolean = awaitingSync.any { events[it]?.id == eventId }

    suspend fun close() {
        synchronized(this) {
            if (closed) return
            if (awaitingSync.isNotEmpty()) {
                // 补偿盘若已恢复，必须在释放目录锁前把未确认事件持久化，避免后台尚未刷新时退出丢失。
                writable = false
                refreshStorage()
            }
            closed = true
        }
        worker?.cancel()
        worker?.join()
        replayMutex.withLock {
            directoryLock.release()
            lockChannel.close()
        }
    }

    private companion object {
        val PENDING_FILE = Regex("[.]pending-[0-9]+[.]tmp")
        const val RESERVE_BYTES = 4 * 1024 * 1024
        const val MIN_FREE_BYTES = 1024L * 1024
    }

    private fun forceDirectory(path: Path) {
        FileChannel.open(path, StandardOpenOption.READ).use { it.force(true) }
    }
}

/** 事件需要停用密钥，但当前仍有请求读取该密钥；保留事件，下一轮非阻塞重试。 */
internal class DurableWriteDeferredException : RuntimeException(null, null, false, false)

@Serializable
internal data class EncryptedOutboxEvent(val id: String, val nonce: String, val ciphertext: String, val version: Int = 1)

@Serializable
internal data class DurableChannelQuotaCharge(
    val channelId: String,
    val channelKeyId: String,
    val period: Long,
    val resetRevision: Long = 0,
    val receiptId: String,
    val tokens: Long,
    val usdCost: String,
)

@Serializable
internal data class DurableWritePayload(
    val kind: String,
    val id: String = UUID.randomUUID().toString(),
    val createdAt: Long = System.currentTimeMillis(),
    val quotaReceiptId: String? = null,
    val logReceiptId: String? = null,
    val outcomeReceiptId: String? = null,
    val clientKeyId: String? = null,
    val period: Long? = null,
    val quotaRevision: Long = 0,
    val channelQuotaChannelId: String? = null,
    val channelQuotaKeyId: String? = null,
    val channelQuotaPeriod: Long? = null,
    val channelQuotaRevision: Long = 0,
    val channelQuotaReceiptId: String? = null,
    val channelQuotaCharges: List<DurableChannelQuotaCharge> = emptyList(),
    val tokens: Long = 0,
    val usdCost: String = "0",
    val requestLog: DurableRequestLog? = null,
    val channelId: String? = null,
    val keyId: String? = null,
    val expectedStateVersion: Long = 0,
    val requestId: String = "",
    val probeKeyId: String? = null,
    val probeChannelId: String? = null,
    val probeStateVersion: Long? = null,
    val probeUntil: Long? = null,
    val signalType: String? = null,
    val httpStatus: Int? = null,
    val responseBody: String? = null,
    val upstreamCode: String? = null,
    val signalMessage: String? = null,
    val audit: DurableAdminAudit? = null,
)

@Serializable
internal data class DurableRequestLog(
    val requestId: String, val traceId: String? = null, val clientKeyId: String? = null, val clientKeyName: String? = null,
    val clientIp: String? = null, val clientUserAgent: String? = null, val alias: String, val channelId: String? = null,
    val channelName: String? = null, val channelKeyId: String? = null, val channelKeyName: String? = null,
    val upstreamModel: String? = null, val protocol: String, val upstreamProtocol: String? = null, val stream: Boolean? = null,
    val statusCode: Int, val firstTokenMs: Long? = null, val totalMs: Long, val inputTokens: Long? = null,
    val outputTokens: Long? = null, val cachedTokens: Long? = null, val cachedWriteTokens: Long? = null,
    val reasoningTokens: Long? = null, val reasoningEffort: String? = null, val totalTokens: Long? = null,
    val usageKnown: Boolean, val costAmount: String? = null, val costCurrency: String? = null,
    val inputPricePerMillion: String? = null, val outputPricePerMillion: String? = null,
    val cachedInputPricePerMillion: String? = null, val cachedInputWritePricePerMillion: String? = null,
    val pricingMode: String, val perRequestPrice: String? = null, val priceTiersJson: String,
    val errorCode: String? = null, val failureStage: String? = null, val errorMessage: String? = null,
    val upstreamErrorCode: String? = null, val upstreamErrorBody: String? = null, val createdAt: Long,
    val upstreamAttempts: Int? = null, val attemptsJson: String, val pricingModelId: String? = null, val id: Long = 0,
    val requestBody: String? = null, val requestBodySizeBytes: Long? = null, val requestBodySizeExact: Boolean = true,
    val requestBodyCaptured: Boolean = requestBody != null, val requestBodyTruncated: Boolean = false,
    val redactionComparisonCacheKey: String? = null,
) {
    fun toRecord() = RequestLogRecord(
        requestId, traceId, clientKeyId, clientKeyName, clientIp, clientUserAgent, alias, channelId, channelName,
        channelKeyId, channelKeyName, upstreamModel, requireNotNull(GatewayProtocol.fromValue(protocol)),
        upstreamProtocol?.let(GatewayProtocol::fromValue), stream, statusCode, firstTokenMs, totalMs, inputTokens,
        outputTokens, cachedTokens, cachedWriteTokens, reasoningTokens, reasoningEffort, totalTokens, usageKnown,
        costAmount?.toBigDecimal(), costCurrency, inputPricePerMillion?.toBigDecimal(), outputPricePerMillion?.toBigDecimal(),
        cachedInputPricePerMillion?.toBigDecimal(), cachedInputWritePricePerMillion?.toBigDecimal(),
        PricingMode.fromValue(pricingMode), perRequestPrice?.toBigDecimal(), PricingTierCodec.decode(priceTiersJson),
        errorCode, FailureStage.fromValue(failureStage), errorMessage, upstreamErrorCode, upstreamErrorBody, createdAt,
        upstreamAttempts, UpstreamAttemptCodec.decode(attemptsJson), pricingModelId, id, requestBody,
        requestBodySizeBytes, requestBodySizeExact, requestBodyCaptured, requestBodyTruncated,
        redactionComparisonCacheKey,
    )

    companion object {
        /** 与 request_logs.alias 的列宽保持一致；超长模型名必须截断后才能入库和重放。 */
        private const val MAX_ALIAS_LENGTH = 100

        fun from(record: RequestLogRecord) = DurableRequestLog(
            requestId = record.requestId, traceId = record.traceId, clientKeyId = record.clientKeyId,
            clientKeyName = record.clientKeyName, clientIp = record.clientIp, clientUserAgent = record.clientUserAgent,
            alias = record.alias.take(MAX_ALIAS_LENGTH), channelId = record.channelId, channelName = record.channelName,
            channelKeyId = record.channelKeyId, channelKeyName = record.channelKeyName, upstreamModel = record.upstreamModel,
            protocol = record.protocol.value, upstreamProtocol = record.upstreamProtocol?.value, stream = record.stream,
            statusCode = record.statusCode, firstTokenMs = record.firstTokenMs, totalMs = record.totalMs,
            inputTokens = record.inputTokens, outputTokens = record.outputTokens, cachedTokens = record.cachedTokens,
            cachedWriteTokens = record.cachedWriteTokens, reasoningTokens = record.reasoningTokens,
            reasoningEffort = record.reasoningEffort, totalTokens = record.totalTokens, usageKnown = record.usageKnown,
            costAmount = record.costAmount?.toPlainString(), costCurrency = record.costCurrency,
            inputPricePerMillion = record.inputPricePerMillion?.toPlainString(),
            outputPricePerMillion = record.outputPricePerMillion?.toPlainString(),
            cachedInputPricePerMillion = record.cachedInputPricePerMillion?.toPlainString(),
            cachedInputWritePricePerMillion = record.cachedInputWritePricePerMillion?.toPlainString(),
            pricingMode = record.pricingMode.value, perRequestPrice = record.perRequestPrice?.toPlainString(),
            priceTiersJson = PricingTierCodec.encode(record.priceTiers), errorCode = record.errorCode,
            failureStage = record.failureStage?.value, errorMessage = record.errorMessage,
            upstreamErrorCode = record.upstreamErrorCode, upstreamErrorBody = record.upstreamErrorBody,
            createdAt = record.createdAt, upstreamAttempts = record.upstreamAttempts,
            attemptsJson = UpstreamAttemptCodec.encode(record.attempts), pricingModelId = record.pricingModelId,
            id = record.id, requestBody = record.requestBody, requestBodySizeBytes = record.requestBodySizeBytes,
            requestBodySizeExact = record.requestBodySizeExact, requestBodyCaptured = record.requestBodyCaptured,
            requestBodyTruncated = record.requestBodyTruncated,
            redactionComparisonCacheKey = record.redactionComparisonCacheKey,
        )
    }
}

@Serializable
internal data class DurableAdminAudit(
    val actor: String?, val action: String, val method: String, val path: String, val statusCode: Int,
    val requestId: String, val sourceIp: String?, val errorCode: String?, val details: JsonObject? = null,
    val createdAt: Long = System.currentTimeMillis(),
)
