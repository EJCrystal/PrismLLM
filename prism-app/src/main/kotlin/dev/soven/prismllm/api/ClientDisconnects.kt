package dev.soven.prismllm.api

import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ClosedByteChannelException
import java.util.Collections
import java.util.IdentityHashMap

/** 客户端在写响应期间关闭连接时，Ktor 可能以直接异常或包装异常的形式抛出。 */
internal fun Throwable.isClientDisconnect(): Boolean {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = this
    while (current != null && seen.add(current)) {
        if (current is ClosedByteChannelException || current is ChannelWriteException) return true
        current = current.cause
    }
    return false
}
