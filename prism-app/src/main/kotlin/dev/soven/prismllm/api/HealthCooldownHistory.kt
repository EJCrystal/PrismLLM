package dev.soven.prismllm.api

import dev.soven.prismllm.channel.domain.ChannelRecord
import dev.soven.prismllm.requestlog.domain.HealthCooldownEvent
import dev.soven.prismllm.resilience.CooldownChange

/** 本实例的近期变更，按事件数限制内存。解除包含手动清理和自动恢复。 */
internal class HealthCooldownHistory {
    private val events = ArrayDeque<Pair<Long, CooldownChange>>()

    @Synchronized
    fun record(change: CooldownChange) {
        if (events.size == 2048) events.removeFirst()
        events.addLast(System.currentTimeMillis() to change)
    }

    fun forChannel(channel: ChannelRecord, from: Long, to: Long): List<HealthCooldownEvent> {
        val names = channel.keys.associate { it.id to it.name }
        val snapshot = synchronized(this) { events.toList() }
        return snapshot.asReversed().asSequence().filter { (at, _) -> at in from until to }.mapNotNull { (at, change) ->
            val parts = change.stateKey.split(':', limit = 4)
            if (parts.getOrNull(1) != channel.id) return@mapNotNull null
            val scope = when (parts.first()) {
                "ch" -> "channel"
                "key" -> "key"
                "kc" -> "candidate"
                else -> return@mapNotNull null
            }
            HealthCooldownEvent(at, scope, change is CooldownChange.Removed,
                parts.getOrNull(2)?.let { names[it] ?: it }, parts.getOrNull(3), (change as? CooldownChange.Updated)?.reason)
        }.take(50).toList()
    }
}
