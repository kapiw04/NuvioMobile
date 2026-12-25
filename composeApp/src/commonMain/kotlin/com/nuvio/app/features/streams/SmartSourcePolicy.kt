package com.nuvio.app.features.streams

import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.parseRuntimeMinutes
import com.nuvio.app.features.player.PlayerSettingsUiState

// A display name determines a limit, never the identity of an installation. The latter
// contains the manifest URL (potentially with credentials), so keep it in memory only.
internal enum class SourceLimit { Akademik, Dom, Other }

private val akademik = Regex("""\bakademik\b""", RegexOption.IGNORE_CASE)
private val dom = Regex("""\bdom\b""", RegexOption.IGNORE_CASE)
internal fun sourceLimit(name: String): SourceLimit = when {
    akademik.containsMatchIn(name) -> SourceLimit.Akademik
    dom.containsMatchIn(name) -> SourceLimit.Dom
    else -> SourceLimit.Other
}

private val ratePattern = Regex("""(?i)(?<![\d.,-])(\d+(?:[.,]\d+)?)\s*([kmg])(?:bps|bits?/?s|b/s)\b""")
private val qualityPattern = Regex("""(?i)\b(2160p?|4k|1440p?|1080p?|720p?|576p?|480p?|360p?)\b""")
private val sizePattern = Regex("""(?i)(?<![\d.,-])(\d+(?:[.,]\d+)?)\s*([mg])i?b\b(?!/)""")

internal data class SourceCost(val bytes: Long?, val bps: Long?, val height: Int?) {
    fun lowerThan(other: SourceCost): Boolean = when {
        bps != null && other.bps != null -> bps < other.bps
        bytes != null && other.bytes != null -> bytes < other.bytes
        height != null && other.height != null -> height < other.height
        else -> false
    }
}

internal fun StreamItem.sourceCost(durationMs: Long): SourceCost {
    val label = listOfNotNull(name, description, title).distinct().joinToString(" ")
    // Formatted sizes may be rounded or binary. Use an upper bound when bytes are absent.
    val bytes = listOfNotNull(behaviorHints.videoSize, clientResolve?.stream?.raw?.size)
        .maxOrNull()?.takeIf { it > 0 }
        ?: sizePattern.findAll(label).mapNotNull { match ->
            val number = match.groupValues[1].replace(',', '.')
            val value = number.toDoubleOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val unit = if (match.groupValues[2].equals("g", true)) 1_073_741_824L else 1_048_576L
            val digits = number.substringAfter('.', "").length
            var rounding = 1.0
            repeat(digits) { rounding /= 10 }
            ((value + rounding) * unit).toLong()
        }.maxOrNull()
    val labeledRate = ratePattern.findAll(label).mapNotNull { match ->
        val value = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return@mapNotNull null
        val scale = when (match.groupValues[2].lowercase()) {
            "k" -> 1_000
            "m" -> 1_000_000
            else -> 1_000_000_000
        }
        val bits = if (match.value.endsWith("B/s") || match.value.endsWith("Bps")) 8 else 1
        (value * scale * bits).toLong().takeIf { it > 0 }
    }.maxOrNull()
    val average = if (bytes != null && durationMs > 0) {
        kotlin.math.ceil(bytes * 8000.0 / durationMs).toLong()
    } else null
    val height = qualityPattern.find("$label ${behaviorHints.filename.orEmpty()}")?.value
        ?.lowercase()?.replace("4k", "2160")?.removeSuffix("p")?.toIntOrNull()
    return SourceCost(bytes, listOfNotNull(labeledRate, average).maxOrNull(), height)
}

/** The active configuration is mandatory for recovery and automatic episode transitions.
 * With no active player, Dom requires an explicit, exclusive selection in settings. */
internal data class SmartSourcePolicy(
    val movie: Boolean,
    val season: Int?,
    val episode: Int?,
    val durationMs: Long,
    val addonId: String? = null,
    val addonName: String? = null,
    val allowDomStart: Boolean = false,
) {
    fun permits(stream: StreamItem): Boolean {
        if (addonId != null && stream.addonId != addonId) return false
        val limit = sourceLimit(stream.addonName)
        if (addonName != null && sourceLimit(addonName) != limit) return false
        if (limit == SourceLimit.Dom && addonId == null && !allowDomStart) return false
        if (!movie && episode != null) {
            val resolve = stream.clientResolve
            if (resolve?.episode != null && resolve.episode != episode) return false
            if (season != null && resolve?.season != null && resolve.season != season) return false
            val filenames = listOfNotNull(stream.behaviorHints.filename, resolve?.filename, resolve?.stream?.raw?.filename)
                .ifEmpty { listOfNotNull(stream.title, stream.description) }
            for (filename in filenames.distinct()) {
                val (s, e) = FilenameEpisodeMatcher.extractSeasonEpisode(filename) ?: continue
                if (e != episode || (s != null && season != null && s != season)) return false
            }
        }
        return when (limit) {
            SourceLimit.Akademik -> {
                val ceiling = if (movie) 2_000_000_000L else 750_000_000L
                stream.sourceCost(durationMs).bytes?.let { it in 1 until ceiling } == true
            }
            SourceLimit.Dom -> stream.sourceCost(durationMs).bps?.let { it in 1..15_000_000L } == true
            SourceLimit.Other -> true
        }
    }
}

internal fun PlayerSettingsUiState.explicitDomSelection(): Boolean =
    streamAutoPlaySelectedAddons.singleOrNull()?.let { sourceLimit(it) == SourceLimit.Dom } == true

/** Reuse the normal source and regex filters, including when the initial pick was manual.
 * Binge group preference must never override the regex or a source restriction. */
internal fun matchingAddonStreams(
    streams: List<StreamItem>,
    settings: PlayerSettingsUiState,
    installedAddonNames: Set<String>,
    debridEnabled: Boolean,
    activeResolverProviderId: String?,
): List<StreamItem> = if (settings.streamAutoPlayMode == StreamAutoPlayMode.REGEX_MATCH &&
    !StreamAutoPlayPolicy.isRegexSelectionConfigured(settings.streamAutoPlayRegex)
) emptyList() else StreamAutoPlaySelector.evaluateAutoPlayStream(
    streams = streams,
    mode = if (settings.streamAutoPlayMode == StreamAutoPlayMode.MANUAL) StreamAutoPlayMode.FIRST_STREAM
        else settings.streamAutoPlayMode,
    regexPattern = settings.streamAutoPlayRegex,
    source = settings.streamAutoPlaySource,
    installedAddonNames = installedAddonNames,
    selectedAddons = settings.streamAutoPlaySelectedAddons,
    selectedPlugins = settings.streamAutoPlaySelectedPlugins,
    debridEnabled = debridEnabled,
    activeResolverProviderId = activeResolverProviderId,
).readyStreams

internal fun startPolicy(
    type: String, videoId: String, parentMetaId: String?, season: Int?, episode: Int?, settings: PlayerSettingsUiState,
): SmartSourcePolicy {
    val meta = MetaDetailsRepository.peek(type, parentMetaId ?: videoId)
    val movie = type.equals("movie", true) && episode == null
    val minutes = if (movie) parseRuntimeMinutes(meta?.runtime) else meta?.videos?.firstOrNull { it.id == videoId }?.runtime
    return SmartSourcePolicy(movie, season, episode, (minutes ?: 0) * 60_000L, allowDomStart = settings.explicitDomSelection())
}

internal fun CachedStreamLink.canReuse(policy: SmartSourcePolicy, settings: PlayerSettingsUiState): Boolean {
    if (!addonId.startsWith("addon:")) return true
    val enabled = AddonRepository.uiState.value.addons.any {
        it.enabled && it.manifest != null && it.streamAddonInstanceId(it.manifest.id) == addonId &&
            it.displayTitle == addonName
    }
    if (!enabled) return false
    val stream = StreamItem(
        name = streamName, description = streamDescription, url = url, infoHash = infoHash,
        addonName = addonName, addonId = addonId, nzbUrl = nzbUrl,
        behaviorHints = StreamBehaviorHints(filename = filename, videoSize = videoSize),
    )
    return policy.permits(stream) &&
        matchingAddonStreams(listOf(stream), settings, setOf(addonName), false, null).isNotEmpty()
}
