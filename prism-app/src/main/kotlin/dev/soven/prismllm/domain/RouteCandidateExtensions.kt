package dev.soven.prismllm.domain

import dev.soven.prismllm.channel.domain.ChannelKeyRecord
import dev.soven.prismllm.routing.domain.candidate.RouteCandidate

val RouteCandidate.channelKey: ChannelKeyRecord?
    get() = credential as? ChannelKeyRecord
