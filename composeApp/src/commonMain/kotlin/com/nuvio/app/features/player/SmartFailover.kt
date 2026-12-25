package com.nuvio.app.features.player

import com.nuvio.app.features.streams.SourceCost
import com.nuvio.app.features.streams.StreamDebridCacheState
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.sourceCost

internal enum class RecoveryCause { Error, Opening, Buffering, EarlyEnd }
internal enum class RecoveryStatus { Offline, Searching, Switching }

/** Feed only transitions. Two completed stalls of at least three seconds within
 * the last minute shorten the next deadline. No timers run during steady playback. */
internal class BufferWindow {
    private val recent = ArrayDeque<Long>()

    fun deadlineMs(now: Long): Long {
        while (recent.isNotEmpty() && now - recent.first() > 60_000) recent.removeFirst()
        return if (recent.size >= 2) 3_000 else 12_000
    }

    fun finished(start: Long, end: Long) {
        if (end - start >= 3_000) recent.addLast(end)
    }
}

internal fun String.isWebStream() = startsWith("https://", true) || startsWith("http://", true)

internal val StreamItem.safeToResolve: Boolean
    get() = serverTarget == null && nzbUrl == null && ytId == null &&
        debridCacheStatus?.state != StreamDebridCacheState.NOT_CACHED && clientResolve?.isCached != false &&
        (playableDirectUrl?.isWebStream() == true || isDirectDebridStream || isCachedDebridTorrentStream)

internal fun StreamItem.recoveryKeys(): Set<String> = buildSet {
    playerSourceIdentityKey()?.let(::add)
    playableDirectUrl?.let { add("url:$it") }
    behaviorHints.filename?.takeIf { it.isNotBlank() }?.let { add("file:${it.lowercase()}") }
    p2pInfoHash?.let { add("hash:${it.lowercase()}") }
}

/** Small, in-memory history owned by this player (one profile and title).
 * Never learns from an outage. A full half minute of smooth playback is positive evidence. */
internal class PlaybackHistory {
    private data class Family(val addon: String, val group: String?, val height: Int?)
    private val results = linkedMapOf<Family, Int>()
    private var sustainableBps: Long? = null
    private var constrained = false

    private fun family(stream: StreamItem, cost: SourceCost) =
        Family(stream.addonId, stream.behaviorHints.bingeGroup, cost.height)

    fun observe(stream: StreamItem, durationMs: Long, stable: Boolean, buffering: Boolean = false) {
        val cost = stream.sourceCost(durationMs)
        val key = family(stream, cost)
        results.remove(key)
        results[key] = if (stable) 1 else -1
        if (results.size > 24) results.remove(results.keys.first())
        if (buffering) constrained = true
        if (stable && constrained) sustainableBps = cost.bps
    }

    fun rank(
        candidates: List<StreamItem>,
        durationMs: Long,
        bufferingFrom: StreamItem? = null,
        bandwidthBps: Long? = null,
    ): List<StreamItem> {
        val current = bufferingFrom?.sourceCost(durationMs)
        val budget = if (current != null) bandwidthBps?.times(0.75) else sustainableBps?.times(1.15)
        val choices = candidates.map { it to it.sourceCost(durationMs) }
            .filter { (_, cost) -> current == null || cost.lowerThan(current) }
        return choices.sortedWith(
            compareBy<Pair<StreamItem, SourceCost>> { (_, cost) ->
                when {
                    budget == null -> 0
                    cost.bps == null -> 2
                    cost.bps > budget -> 1
                    else -> 0
                }
            }.thenByDescending { (stream, cost) -> results[family(stream, cost)] ?: 0 }
                .thenBy { (_, cost) ->
                    // Keep the add-on's order among suitable encodes. If none fit, use the lightest.
                    if (current != null && (budget == null || (cost.bps ?: Long.MAX_VALUE) > budget)) {
                        cost.bps ?: cost.bytes ?: cost.height?.toLong() ?: Long.MAX_VALUE
                    } else 0L
                },
        ).map { it.first }
    }
}

internal class RecoverySession {
    var refreshUsed = false
    var reconnects = 0
    var candidates: List<StreamItem>? = null
    val tried = mutableSetOf<String>()
}

internal interface RecoveryNetwork {
    fun online(): Boolean
    suspend fun awaitOnline()
}

internal expect object PlaybackConnectivity : RecoveryNetwork
