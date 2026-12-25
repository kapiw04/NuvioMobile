package com.nuvio.app.features.player

import kotlinx.coroutines.CompletableDeferred
import com.nuvio.app.features.streams.StreamBehaviorHints
import android.app.Application
import android.content.Context
import androidx.compose.ui.Modifier
import com.nuvio.app.features.streams.StreamAutoPlayMode
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlayerSourceFallbackTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val failedUrl = "https://example.com/failed.mkv"
    private val candidates = (1..5).map { index ->
        StreamItem(name = "Source $index", url = "https://example.com/source-$index.mkv", addonName = "Test", addonId = "test")
    }

    @Before
    fun initialize() {
        val context = RuntimeEnvironment.getApplication()
        listOf("nuvio_watch_progress", "nuvio_player_settings").forEach {
            context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }
        PlayerSettingsStorage.initialize(context)
        WatchProgressStorage.initialize(context)
        WatchProgressRepository.clearLocalState()
    }

    @After
    fun cleanup() {
        scope.cancel()
        WatchProgressRepository.clearLocalState()
    }

    @Test
    fun nextCandidateIsTheFirstMatchNotTriedYet() {
        val tried = setOfNotNull(candidates[0].playerSourceIdentityKey())

        val next = nextSourceFallbackCandidate(candidates, settings(), tried)

        assertEquals(candidates[1], next)
    }

    @Test
    fun otherCopiesOfTheFailedTorrentAreSkipped() {
        val sameTorrent = StreamItem(name = "Same", url = "https://example.com/same.mkv", infoHash = HASH, addonName = "Test", addonId = "test")
        val other = candidates[0]

        val next = nextSourceFallbackCandidate(listOf(sameTorrent, other), settings(), emptySet(), failedInfoHash = HASH)

        assertEquals(other, next)
    }

    @Test
    fun noCandidateWhenEverySourceWasTried() {
        val tried = candidates.mapNotNull { it.playerSourceIdentityKey() }.toSet()

        assertNull(nextSourceFallbackCandidate(candidates, settings(), tried))
    }

    @Test
    fun regexModeOnlyFallsBackToMatchingSources() {
        val regexSettings = settings().copy(streamAutoPlayMode = StreamAutoPlayMode.REGEX_MATCH, streamAutoPlayRegex = "Source 3")

        assertEquals(candidates[2], nextSourceFallbackCandidate(candidates, regexSettings, emptySet()))
    }

    @Test
    fun replacementBeforePlaybackStartedKeepsTheResumePosition() {
        val runtime = runtime(initialPositionMs = 120_000L)

        runtime.playReplacementSource(candidates[0], candidates[0].url!!, "tt2026")

        assertEquals(candidates[0].url, runtime.activeSourceUrl)
        assertEquals(120_000L, runtime.activeInitialPositionMs)
        assertEquals(candidates[0].url, runtime.autoSelectedSourceUrl)
    }

    @Test
    fun noFallbackAfterTheConfiguredNumberOfSources() {
        val runtime = runtime()
        runtime.playerSettingsUiState = runtime.playerSettingsUiState.copy(streamAutoPlayFallbackMaxSources = 2)
        runtime.sourceFallbackAttempts = 2

        assertFalse(runtime.tryFallbackToNextSourceAfterError("failed"))
    }

    @Test
    fun sourcePickedByTheUserNeverFallsBack() {
        assertFalse(runtime(autoSelected = false).tryFallbackToNextSourceAfterError("failed"))
    }

    @Test
    fun engineSwitchOnErrorExcludesTheFallback() {
        val runtime = runtime()
        runtime.playerSettingsUiState = runtime.playerSettingsUiState.copy(autoSwitchPlaybackEngineOnError = true)

        assertFalse(runtime.tryFallbackToNextSourceAfterError("failed"))
    }

    @Test
    fun failureAfterPlaybackStartedNeverFallsBack() {
        val runtime = runtime()
        runtime.initialLoadCompleted = true

        assertFalse(runtime.tryFallbackToNextSourceAfterError("failed"))
    }

    @Test
    fun manualSourceSelectionModeNeverFallsBack() {
        val runtime = runtime()
        runtime.playerSettingsUiState = runtime.playerSettingsUiState.copy(streamAutoPlayMode = StreamAutoPlayMode.MANUAL)

        assertFalse(runtime.tryFallbackToNextSourceAfterError("failed"))
    }

    @Test
    fun theNextEpisodeAutoPlayPickedStartsTheFallbackOver() {
        val runtime = runtime()
        runtime.sourceFallbackAttempts = 2
        runtime.sourceFallbackTriedKeys += "earlier episode"
        val nextUrl = "https://example.com/next-episode.mkv"
        runtime.activeSourceUrl = nextUrl

        runtime.restartSourceFallback(nextUrl, PlayerSourceFallbackTried(keys = setOf("tried while resolving"), attempts = 1))

        assertEquals(nextUrl, runtime.autoSelectedSourceUrl)
        assertEquals(1, runtime.sourceFallbackAttempts)
        assertEquals(setOf("tried while resolving"), runtime.sourceFallbackTriedKeys)
    }

    @Test
    fun anEpisodeTheUserPickedHasNothingToFallBackFrom() {
        val runtime = runtime()
        val pickedUrl = "https://example.com/picked-episode.mkv"
        runtime.activeSourceUrl = pickedUrl

        runtime.restartSourceFallback(pickedUrl, autoSelection = null)

        assertNull(runtime.autoSelectedSourceUrl)
        assertEquals(0, runtime.sourceFallbackAttempts)
        assertFalse(runtime.tryFallbackToNextSourceAfterError("failed"))
    }

    private val connected = object : RecoveryNetwork {
        override fun online() = true
        override suspend fun awaitOnline() = error("Unexpected wait")
    }

    private fun campus() = runtime(autoSelected = false, initialPositionMs = 42_000L).apply {
        activeProviderAddonId = "addon:aio:campus"
        activeProviderName = "Akademik"
        activeSeasonNumber = 1
        activeEpisodeNumber = 2
        activeVideoId = "tt2026:1:2"
        activeStream = campusSource(failedUrl, 700_000_000)
        playerSettingsUiState = settings().copy(streamAutoPlayMode = StreamAutoPlayMode.MANUAL)
    }

    private fun campusSource(url: String, size: Long = 300_000_000) = StreamItem(
        addonId = "addon:aio:campus", addonName = "Akademik", url = url,
        behaviorHints = StreamBehaviorHints(videoSize = size),
    )

    @Test fun startupKeepsPendingResumeAndRejectsDomAndOversizeBeforeOpening() {
        val player = campus()
        val valid = campusSource("https://local/good")
        val sources = listOf(
            valid.copy(addonId = "addon:aio:home", addonName = "Dom"),
            campusSource("https://local/large", 750_000_000), valid,
        )
        player.recover(RecoveryCause.Opening, "failed", connected, { sources }, { true })
        assertEquals(valid, player.activeStream)
        assertEquals(42_000L, player.activeInitialPositionMs)
        assertEquals("tt2026:1:2", player.activeVideoId)
        assertEquals(1, player.sourceFallbackAttempts)
        assertNull(player.errorMessage)
    }

    @Test fun stallResumesFromLastRenderedPositionAndOldCallbacksAreRejected() {
        val player = campus()
        val old = player.activePlaybackKey
        player.initialSeekApplied = true
        player.initialLoadCompleted = true
        player.updatePlaybackSnapshot(PlayerPlaybackSnapshot(isLoading = false, positionMs = 80_123, durationMs = 900_000))
        player.updatePlaybackSnapshot(PlayerPlaybackSnapshot(isLoading = true, positionMs = 0, durationMs = 900_000))
        val light = campusSource("https://local/light")
        player.recover(RecoveryCause.Buffering, "failed", connected, {
            listOf(campusSource("https://local/larger", 710_000_000), light)
        }, { true })
        assertEquals(light, player.activeStream)
        assertEquals(80_123L, player.activeInitialPositionMs)
        assertFalse(player.updatePlaybackSnapshot(PlayerPlaybackSnapshot(isEnded = true), old))
    }

    @Test fun duplicateErrorsAndManualOverrideCancelThePendingLookup() {
        val player = campus()
        val search = CompletableDeferred<List<StreamItem>>()
        var lookups = 0
        repeat(3) {
            player.recover(RecoveryCause.Error, "failed", connected, { lookups++; search.await() }, { true })
        }
        assertEquals(1, lookups)
        player.restartSourceFallback("https://local/picked", null)
        player.activeSourceUrl = "https://local/picked"
        search.complete(listOf(campusSource("https://local/late")))
        assertEquals("https://local/picked", player.activeSourceUrl)
        assertNull(player.recoveryStatus)
    }

    @Test fun workerCompletionReturnsToPlayerThreadBeforeReadingTracksOrSwitching() {
        val player = campus()
        val search = CompletableDeferred<List<StreamItem>>()
        val replacement = campusSource("https://local/replacement")
        var thread: Thread? = null
        player.recover(RecoveryCause.Error, "failed", connected, { search.await() }, {
            thread = Thread.currentThread()
            true
        })
        thread = null
        kotlin.concurrent.thread { search.complete(listOf(replacement)) }.join()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(android.os.Looper.getMainLooper().thread, thread)
        assertEquals(replacement, player.activeStream)
    }

    @Test fun outageReopensSameStreamWithoutLookupOrPenalty() {
        val player = campus()
        val online = CompletableDeferred<Unit>()
        val network = object : RecoveryNetwork {
            override fun online() = online.isCompleted
            override suspend fun awaitOnline() = online.await()
        }
        val old = player.activePlaybackKey
        var fetched = false
        player.recover(RecoveryCause.Error, "failed", network, { fetched = true; emptyList() }, { true })
        assertEquals(RecoveryStatus.Offline, player.recoveryStatus)
        online.complete(Unit)
        assertFalse(fetched)
        assertEquals(failedUrl, player.activeSourceUrl)
        assertEquals(0, player.sourceFallbackAttempts)
        assertEquals(42_000L, player.activeInitialPositionMs)
        assertFalse(old == player.activePlaybackKey)
    }

    @Test fun exhaustedOutagesNeverStartAReplacementSearch() {
        val player = campus()
        val network = object : RecoveryNetwork {
            var connected = false
            override fun online() = connected
            override suspend fun awaitOnline() { connected = true }
        }
        repeat(3) {
            network.connected = false
            player.recover(RecoveryCause.Error, "failed", network, { error("Unexpected lookup") }, { true })
        }
        assertEquals(2, player.recoveryGeneration)
        assertEquals(0, player.sourceFallbackAttempts)
        assertTrue(player.errorMessage != null)
    }

    @Test fun repeatedFailuresStopAtBudgetWithoutCycling() {
        val player = campus()
        player.playerSettingsUiState = player.playerSettingsUiState.copy(streamAutoPlayFallbackMaxSources = 2)
        val options = listOf(failedUrl, "https://local/b", "https://local/b", "https://local/c", "https://local/d")
        repeat(4) {
            player.recover(RecoveryCause.Error, "failed", connected, { options.map { campusSource(it) } }, { true })
        }
        assertEquals("https://local/c", player.activeSourceUrl)
        assertEquals(2, player.sourceFallbackAttempts)
        assertEquals("failed", player.errorMessage)
    }

    @Test fun expiringLinksGetOnlyOneFreshCredentialAttempt() {
        val player = campus()
        val old = player.activeStream!!.copy(infoHash = HASH)
        player.activeStream = old
        player.linkCacheSourceUrl = failedUrl
        val requests = mutableListOf<Boolean>()
        val fresh = old.copy(url = "https://local/file?token=new")
        val different = campusSource("https://local/different")
        repeat(2) {
            player.recover(RecoveryCause.Error, "failed", connected, { refresh ->
                requests += refresh
                listOf(different, fresh)
            }, { true })
            if (it == 0) assertEquals(fresh.url, player.activeSourceUrl)
        }
        assertEquals(listOf(true, false), requests)
        assertEquals(different.url, player.activeSourceUrl)
    }

    @Test fun noSourceChangeWhilePausedScrubbingOrChoosingManually() {
        val player = campus()
        var queries = 0
        fun error() = player.recover(RecoveryCause.Error, "failed", connected, { queries++; emptyList() }, { true })
        player.shouldPlay = false
        error()
        player.shouldPlay = true
        player.isScrubbingTimeline = true
        error()
        player.isScrubbingTimeline = false
        player.showSourcesPanel = true
        error()
        player.showSourcesPanel = false
        player.playerSettingsUiState = player.playerSettingsUiState.copy(streamAutoPlayFallbackOnFailure = false)
        error()
        assertEquals(0, queries)
        assertEquals(failedUrl, player.activeSourceUrl)
    }

    @Test fun earlyEndUsesReachedPositionAndKeepsEpisode() {
        val player = campus()
        player.initialSeekApplied = true
        player.initialLoadCompleted = true
        val playing = PlayerPlaybackSnapshot(isLoading = false, isPlaying = true, positionMs = 321_000, durationMs = 1_800_000)
        player.updatePlaybackSnapshot(playing)
        player.updatePlaybackSnapshot(playing.copy(isPlaying = false, isEnded = true, positionMs = 1_800_000))
        assertTrue(player.playbackSnapshot.endedEarly)
        player.recover(RecoveryCause.EarlyEnd, "failed", connected, { listOf(campusSource("https://local/new")) }, { true })
        assertEquals(321_000L, player.activeInitialPositionMs)
        assertEquals("tt2026:1:2", player.activeVideoId)
        assertEquals(2, player.activeEpisodeNumber)
    }

    @Test fun sameSourceReopenBudgetSurvivesSpuriousReadyEvents() {
        val session = PlaybackReopenSession(null)
        val results = List(4) {
            session.onReady()
            session.onFailure(PlaybackSourceFailure.ClosedStream, 120_000L, 3_600_000L)
        }
        assertEquals(listOf(true, true, false, false), results)
    }

    private fun settings() = PlayerSettingsUiState(
        streamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM,
        streamAutoPlayFallbackOnFailure = true,
        autoSwitchPlaybackEngineOnError = false,
        streamReuseLastLinkEnabled = false,
    )

    private fun nextSourceFallbackCandidate(
        streams: List<StreamItem>,
        settings: PlayerSettingsUiState,
        triedKeys: Set<String>,
        failedInfoHash: String? = null,
    ) = nextSourceFallbackCandidate(
        streams = streams,
        settings = settings,
        triedKeys = triedKeys,
        failedAddonId = "test",
        failedInfoHash = failedInfoHash,
        installedAddonNames = setOf("Test"),
        debridEnabled = false,
        activeResolverProviderId = null,
    )

    private fun runtime(autoSelected: Boolean = true, initialPositionMs: Long = 0L) = PlayerScreenRuntime(
        PlayerScreenArgs(
            profileId = 1,
            title = "Movie",
            sourceUrl = failedUrl,
            sourceAudioUrl = null,
            sourceHeaders = emptyMap(),
            sourceResponseHeaders = emptyMap(),
            streamType = null,
            providerName = "Test",
            streamTitle = "Failed",
            streamSubtitle = null,
            initialBingeGroup = null,
            pauseDescription = null,
            onBack = {},
            onOpenInExternalPlayer = null,
            onOpenExternalUrl = null,
            modifier = Modifier,
            logo = null,
            poster = null,
            background = null,
            seasonNumber = null,
            episodeNumber = null,
            episodeTitle = null,
            episodeThumbnail = null,
            contentType = "movie",
            videoId = "tt2026",
            parentMetaId = "tt2026",
            parentMetaType = "movie",
            providerAddonId = "test",
            torrentInfoHash = null,
            torrentFileIdx = null,
            torrentFilename = null,
            torrentTrackers = emptyList(),
            initialPositionMs = initialPositionMs,
            initialProgressFraction = null,
            stream = StreamItem(name = "Failed", url = failedUrl, addonName = "Test", addonId = "test"),
            sourceAutoSelected = autoSelected,
        ),
    ).apply {
        scope = this@PlayerSourceFallbackTest.scope
        playerSettingsUiState = settings()
    }

    private companion object {
        const val HASH = "0123456789abcdef0123456789abcdef01234567"
    }
}
