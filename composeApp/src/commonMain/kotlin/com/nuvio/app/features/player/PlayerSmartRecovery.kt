package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.buildAddonResourceUrl
import com.nuvio.app.features.addons.fetchAddonResponseText
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.details.parseRuntimeMinutes
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.streams.SmartSourcePolicy
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamParser
import com.nuvio.app.features.streams.StreamSearchSessions
import com.nuvio.app.features.streams.hasLikelyExpiringPlaybackCredentials
import com.nuvio.app.features.streams.matchingAddonStreams
import com.nuvio.app.features.streams.streamAddonInstanceId
import com.nuvio.app.features.streams.supportsStream
import com.nuvio.app.isIos
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString
import kotlin.time.TimeSource

internal val PlayerScreenRuntime.smartRecoveryEnabled: Boolean
    get() = !isIos && playerSettingsUiState.streamAutoPlayFallbackOnFailure &&
        !playerSettingsUiState.externalPlayerEnabled && activeVideoId != null &&
        activeProviderAddonId?.startsWith("addon:") == true && activeSourceUrl.isWebStream() &&
        activeSourceAudioUrl == null && activeTorrentInfoHash == null && activeStream?.nzbUrl == null &&
        activeStream?.serverTarget == null && activeStream?.ytId == null && !isPartySynced

private enum class WatchState { Idle, Opening, Playing, Buffering, EarlyEnd }

@Composable
internal fun PlayerScreenRuntime.BindSmartRecovery() {
    if (!smartRecoveryEnabled) return
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val key = activePlaybackKey
    val stalls = remember(key) { BufferWindow() }
    val clock = remember(key) { TimeSource.Monotonic.markNow() }
    val state by remember(key, lifecycle) {
        derivedStateOf {
            val snapshot = playbackSnapshot
            when {
                !lifecycle.isAtLeast(Lifecycle.State.STARTED) || !shouldPlay || isScrubbingTimeline ||
                    showSourcesPanel || showEpisodesPanel || errorMessage != null ||
                    snapshot.isEnded || showParentalGuide -> WatchState.Idle
                playbackSnapshotKey == key && snapshot.endedEarly -> WatchState.EarlyEnd
                playbackSnapshotKey != key || !initialLoadCompleted -> WatchState.Opening
                snapshot.isLoading || snapshot.isOpening -> WatchState.Buffering
                snapshot.isPlaying && initialSeekApplied -> WatchState.Playing
                else -> WatchState.Idle
            }
        }
    }
    LaunchedEffect(key, state) {
        when (state) {
            WatchState.Idle -> cancelSmartRecovery()
            WatchState.Playing -> {
                cancelSmartRecovery()
                val start = playbackSnapshot.positionMs
                delay(30_000)
                if (playbackSnapshot.positionMs > start && activePlaybackKey == key) {
                    activeStream?.let { playbackHistory.observe(it, playbackSnapshot.durationMs, stable = true) }
                }
            }
            WatchState.Opening -> {
                delay(playerSettingsUiState.streamAutoPlayFallbackStartupTimeoutSeconds * 1_000L)
                if (activePlaybackKey == key && !initialLoadCompleted) recover(RecoveryCause.Opening)
            }
            WatchState.Buffering -> {
                val start = clock.elapsedNow().inWholeMilliseconds
                try {
                    delay(stalls.deadlineMs(start))
                    if (activePlaybackKey == key && (playbackSnapshot.isLoading || playbackSnapshot.isOpening)) {
                        recover(RecoveryCause.Buffering)
                    }
                } finally {
                    if (shouldPlay && !isScrubbingTimeline && playbackSnapshot.isPlaying) {
                        stalls.finished(start, clock.elapsedNow().inWholeMilliseconds)
                    }
                }
            }
            WatchState.EarlyEnd -> recover(RecoveryCause.EarlyEnd)
        }
    }
}

internal fun PlayerScreenRuntime.cancelSmartRecovery() {
    recoveryJob?.cancel()
    recoveryJob = null
    recoveryStatus = null
}

private fun PlayerScreenRuntime.currentInstallation() = AddonRepository.uiState.value.addons.firstOrNull {
    val manifest = it.manifest
    it.enabled && manifest != null && it.streamAddonInstanceId(manifest.id) == activeProviderAddonId &&
        it.displayTitle == activeProviderName && ProfileRepository.activeProfileId == profileId
}

/** Fetch only the exact add-on and episode. Never run other providers, badges or a probe. */
private suspend fun PlayerScreenRuntime.recoverySources(refresh: Boolean): List<StreamItem> {
    val addon = currentInstallation() ?: return emptyList()
    val manifest = addon.manifest ?: return emptyList()
    val type = contentType ?: parentMetaType
    val id = activeVideoId ?: return emptyList()
    val installation = addon.streamAddonInstanceId(manifest.id)
    if (!manifest.supportsStream(type, id)) return emptyList()
    if (!refresh) {
        recovery.candidates?.let { return it }
        StreamSearchSessions.heldAddonStreams(profileId, type, id, activeSeasonNumber, activeEpisodeNumber, installation)
            ?.takeIf { it.isNotEmpty() }?.let { return it }
    }
    return withContext(Dispatchers.Default) {
        val url = buildAddonResourceUrl(manifestUrl = manifest.transportUrl, resource = "stream", type = type, id = id)
        StreamParser.parse(fetchAddonResponseText(url = url, forceRefresh = true), addon.displayTitle, installation, manifest.logoUrl)
    }
}

private fun PlayerScreenRuntime.recoveryPolicy(): SmartSourcePolicy {
    val movie = (contentType ?: parentMetaType).equals("movie", true) && activeEpisodeNumber == null
    val runtime = if (movie) parseRuntimeMinutes(playerMeta?.runtime)
        else playerMetaVideos.firstOrNull { it.id == activeVideoId }?.runtime
    return SmartSourcePolicy(
        movie, activeSeasonNumber, activeEpisodeNumber,
        playbackSnapshot.durationMs.takeIf { it > 0 } ?: ((runtime ?: 0) * 60_000L),
        activeProviderAddonId, activeProviderName,
    )
}

internal fun PlayerScreenRuntime.recover(
    cause: RecoveryCause,
    message: String? = null,
    network: RecoveryNetwork = PlaybackConnectivity,
    lookup: suspend (Boolean) -> List<StreamItem> = { recoverySources(it) },
    installed: () -> Boolean = { currentInstallation() != null },
) {
    if (!smartRecoveryEnabled || recoveryJob?.isActive == true || errorMessage != null) return
    if (!shouldPlay || showSourcesPanel || showEpisodesPanel || isScrubbingTimeline) return
    val key = activePlaybackKey
    val session = recovery
    val failed = activeSourceUrl
    val stream = activeStream ?: StreamItem(
        url = failed, name = activeStreamTitle, description = activeStreamSubtitle,
        addonName = activeProviderName, addonId = activeProviderAddonId ?: return,
    )
    val video = activeVideoId ?: return
    val policy = recoveryPolicy()
    val settings = playerSettingsUiState
    val buffering = cause == RecoveryCause.Buffering
    val expired = cause == RecoveryCause.Error && !session.refreshUsed &&
        (failed == linkCacheSourceUrl || failed.hasLikelyExpiringPlaybackCredentials() ||
            playerController?.credentialsRejected == true)
    fun current() = key == activePlaybackKey && session === recovery && smartRecoveryEnabled &&
        shouldPlay && !isScrubbingTimeline && !showSourcesPanel && !showEpisodesPanel &&
        playerSettingsUiState == settings

    // The lookup can finish on a worker. ExoPlayer requires its application
    // thread for track capture, even when the previous source has failed.
    val job = scope.launch(Dispatchers.Main.immediate, start = CoroutineStart.LAZY) {
        suspend fun stop(reason: String? = null) {
            if (!current()) return
            recoveryStatus = null
            errorMessage = reason ?: message ?: getString(Res.string.smart_exhausted)
            controlsVisible = !playerControlsLocked
        }

        suspend fun handleOutage(): Boolean {
            if (network.online()) return false
            recoveryStatus = RecoveryStatus.Offline
            if (session.reconnects >= 2 || withTimeoutOrNull(60_000) { network.awaitOnline() } == null ||
                !network.online()
            ) {
                stop(getString(Res.string.network_no_internet_connection))
            } else if (current()) {
                session.reconnects++
                prepareRecoveryResume()
                recoveryStatus = RecoveryStatus.Switching
                recoveryGeneration++
            }
            return true
        }

        try {
            if (handleOutage()) return@launch
            if (!installed() || sourceFallbackAttempts >= settings.streamAutoPlayFallbackMaxSources) {
                stop()
                return@launch
            }
            recoveryStatus = RecoveryStatus.Searching
            val candidates = withTimeoutOrNull(10_000) { lookup(expired) }.orEmpty()
            currentCoroutineContext().ensureActive()
            if (!current() || handleOutage()) return@launch
            if (expired) session.refreshUsed = true
            session.candidates = candidates
            val debrid = DebridSettingsRepository.snapshot()
            val eligible = matchingAddonStreams(
                candidates.filter { it.safeToResolve && policy.permits(it) }, settings, setOf(activeProviderName),
                debrid.canResolvePlayableLinks, debrid.activeResolverProviderId,
            )
            val fresh = if (expired) eligible.firstOrNull {
                it.playableDirectUrl != failed && (
                    (stream.p2pInfoHash != null && it.p2pInfoHash == stream.p2pInfoHash) ||
                        (!stream.behaviorHints.filename.isNullOrBlank() &&
                            stream.behaviorHints.filename == it.behaviorHints.filename)
                    )
            } else null
            val excluded = session.tried + sourceFallbackTriedKeys + stream.recoveryKeys() + "url:$failed"
            val ranked = playbackHistory.rank(
                eligible.filter { candidate -> candidate.recoveryKeys().none { it in excluded } },
                policy.durationMs, stream.takeIf { buffering }, playerController?.bandwidthBps,
            )
            val options = listOfNotNull(fresh) + ranked
            for (candidate in options) {
                if (sourceFallbackAttempts >= settings.streamAutoPlayFallbackMaxSources) break
                if (candidate != fresh && candidate.recoveryKeys().any { it in session.tried }) continue
                if (!current() || handleOutage()) return@launch
                val result = withTimeoutOrNull(8_000) {
                    DirectDebridPlaybackResolver.resolveToPlayableStream(
                        candidate, policy.season, policy.episode, forceRefresh = candidate == fresh,
                    )
                }
                currentCoroutineContext().ensureActive()
                if (!current() || handleOutage()) return@launch
                sourceFallbackAttempts++
                session.tried += candidate.recoveryKeys()
                val playable = (result as? DirectDebridPlayableResult.Success)?.stream ?: continue
                val url = playable.playableDirectUrl ?: continue
                if (url == failed || "url:$url" in excluded || !url.isWebStream() || !policy.permits(playable)) continue
                if (!installed()) break
                if (candidate != fresh) playbackHistory.observe(stream, policy.durationMs, false, buffering)
                session.tried += stream.recoveryKeys()
                session.tried += "url:$failed"
                removeFailedStreamFromCache()
                recoveryStatus = RecoveryStatus.Switching
                playReplacementSource(playable, url, video)
                return@launch
            }
            if (!buffering) removeFailedStreamFromCache()
            stop()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            co.touchlab.kermit.Logger.withTag("SmartFailover").w {
                "Recovery failed during $cause (${failure::class.simpleName})"
            }
            if (current() && !handleOutage()) stop()
        } finally {
            if (session === recovery && recoveryJob === currentCoroutineContext()[Job] &&
                recoveryStatus != RecoveryStatus.Switching
            ) recoveryStatus = null
        }
    }
    recoveryJob = job
    job.start()
}

/** Ignore transient zero positions and pending seeks while a replacement is opening. */
internal fun PlayerScreenRuntime.prepareRecoveryResume() {
    if (initialLoadCompleted && initialSeekApplied && playbackSnapshotKey == activePlaybackKey) {
        if (pendingEngineSwitchTrackPreference == null) rememberCurrentTrackPreferenceForEngineSwitch(null)
        val position = reachedSnapshot.positionMs
        if (position > 0) {
            activeInitialPositionMs = position
            activeInitialProgressFraction = null
        }
    }
}
