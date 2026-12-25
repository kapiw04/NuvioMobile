package com.nuvio.app.features.player

import com.nuvio.app.features.streams.*
import kotlin.test.*

class SmartFailoverTest {
    private val id = "addon:aio:campus"
    private val policy = SmartSourcePolicy(false, 1, 2, 1_800_000L, id, "Akademik")
    private fun source(size: Long?, label: String = "1080p", filename: String = "Series.S01E02.mkv") = StreamItem(
        name = label, url = "https://local/$size", addonName = "Akademik", addonId = id,
        behaviorHints = StreamBehaviorHints(filename = filename, videoSize = size),
    )

    @Test fun strictDecimalLimitsAndUnknownSize() {
        assertTrue(policy.permits(source(749_999_999)))
        assertFalse(policy.permits(source(750_000_000)))
        val movie = policy.copy(movie = true, season = null, episode = null)
        assertTrue(movie.permits(source(1_999_999_999)))
        assertFalse(movie.permits(source(2_000_000_000)))
        assertFalse(policy.permits(source(null)))
        assertFalse(policy.permits(source(-1)))
        assertFalse(movie.permits(source(null, "2.0 GB")))
        assertTrue(policy.permits(source(null, "600 MiB")))
    }

    @Test fun domAllows4kOnlyWithinRateAndNeverAsImplicitStart() {
        val dom = policy.copy(addonName = "AIOStreams Dom", addonId = "addon:aio:home")
        fun home(size: Long?, label: String) = source(size, label).copy(addonName = dom.addonName!!, addonId = dom.addonId!!)
        val atLimit = home(3_375_000_000L, "4K • 15 Mbps")
        assertTrue(dom.permits(atLimit))
        assertFalse(dom.permits(home(3_375_000_001L, "4K • 15 Mbps")))
        assertFalse(dom.permits(home(1000, "4K • 15,1 Mbps")))
        assertFalse(dom.permits(home(1000, "2 MBps")))
        assertTrue(dom.copy(durationMs = 0).permits(home(null, "2160p • 14 Mb/s")))
        assertFalse(dom.copy(durationMs = 0).permits(home(123, "4K")))
        assertFalse(policy.permits(atLimit))
        val launch = dom.copy(addonName = null, addonId = null)
        assertFalse(launch.permits(atLimit))
        assertTrue(launch.copy(allowDomStart = true).permits(atLimit))
    }

    @Test fun identicalNamesAndSharedBingeGroupsCannotCrossInstallationsOrEpisodes() {
        val original = source(250_000_000)
        assertFalse(policy.permits(original.copy(addonId = "addon:aio:other")))
        assertFalse(policy.permits(original.copy(addonName = "Dom")))
        assertFalse(policy.permits(source(100, filename = "Series.S01E03.mkv")))
        assertFalse(policy.permits(source(100, filename = "Series.02x02.mkv")))
        assertFalse(policy.permits(original.copy(clientResolve = StreamClientResolve(episode = 7))))
        assertFalse(policy.permits(original.copy(clientResolve = StreamClientResolve(filename = "Show.S01E04.mkv"))))
    }

    @Test fun regexAndSourceRestrictionsStillApplyToManualRecovery() {
        val items = listOf(source(20), source(30, "720p"))
        fun matches(settings: PlayerSettingsUiState) =
            matchingAddonStreams(items, settings, setOf("Akademik"), false, null)
        val defaults = PlayerSettingsUiState()
        val regex = defaults.copy(streamAutoPlayMode = StreamAutoPlayMode.REGEX_MATCH, streamAutoPlayRegex = "720p")
        assertEquals(listOf(items[1]), matches(regex))
        assertTrue(matches(regex.copy(streamAutoPlayRegex = "[")).isEmpty())
        assertTrue(matches(defaults.copy(streamAutoPlaySelectedAddons = setOf("Dom"))).isEmpty())
        assertTrue(matches(defaults.copy(streamAutoPlaySource = StreamAutoPlaySource.ENABLED_PLUGINS_ONLY)).isEmpty())
        assertFalse(items[0].copy(url = "magnet:?xt=abc").safeToResolve)
        assertFalse(items[0].copy(clientResolve = StreamClientResolve(isCached = false)).safeToResolve)
    }

    @Test fun shortStallsExpireAndRepeatedStallsShortenTheDeadline() {
        val stalls = BufferWindow()
        stalls.finished(0, 2_999)
        stalls.finished(4_000, 7_000)
        assertEquals(12_000L, stalls.deadlineMs(8_000))
        stalls.finished(9_000, 12_000)
        assertEquals(3_000L, stalls.deadlineMs(15_000))
        assertEquals(12_000L, stalls.deadlineMs(68_000))
    }

    @Test fun downgradeUsesMeasuredBandwidthAndNextEpisodeLearnsWithoutUpswitching() {
        val history = PlaybackHistory()
        val high = source(700_000_000)
        val medium = source(450_000_000, "720p")
        val low = source(220_000_000, "480p")
        val choices = listOf(high, medium, low)
        assertEquals(medium, history.rank(choices, 1_800_000, high, 3_000_000).first())
        assertEquals(low, history.rank(choices, 1_800_000, high, 1_500_000).first())
        assertTrue(history.rank(choices, 1_800_000, low).isEmpty())
        history.observe(high, 1_800_000, stable = false, buffering = true)
        history.observe(low, 1_800_000, stable = true)
        val next = choices.map { it.copy(url = it.url + "/next") }
        assertEquals(next.last(), history.rank(next, 1_800_000).first())
        assertEquals(next.first(), PlaybackHistory().rank(next, 1_800_000).first())
    }
}
