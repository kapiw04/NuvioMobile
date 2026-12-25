package com.nuvio.android

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.addons.AddonManifest
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.AddonResource
import com.nuvio.app.features.player.AndroidPlaybackEngine
import com.nuvio.app.features.player.PlayerScreen
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.player.PlayerSettingsStorage
import com.nuvio.app.features.player.SubtitleStyleState
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Run on a clean emulator. Only the local add-on supplies stream URLs. */
@RunWith(AndroidJUnit4::class)
class SmartFailoverPlaybackTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun deadLinkRecoversWithEnglishCaptions() = exercise("dead")
    @Test fun rejectedCredentialsRecoverWithEnglishCaptions() = exercise("expired")
    @Test fun stalledOpenRecoversWithEnglishCaptions() = exercise("hang")

    @Test fun midStreamStarvationResumesAfterFirstCaption() = exercise("starved")

    private fun exercise(fault: String) {
        val outage = fault == "dead" && InstrumentationRegistry.getArguments().getString("outage") == "true"
        PlayerSettingsStorage.initialize(compose.activity.applicationContext)
        val rejectedAgents = ConcurrentLinkedQueue<String>()
        val lookupAt = AtomicLong()
        val startedAt = SystemClock.elapsedRealtime()
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val video = assets.open("subtitles/video.mp4").use { it.readBytes() }
        val captions = assets.open("subtitles/captions.srt").use { it.readBytes() }
        val paths = ConcurrentLinkedQueue<String>()
        ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).use { server ->
            val base = "http://127.0.0.1:${server.localPort}"
            val manifest = "$base/manifest.json"
            val dom = "$base/dom/manifest.json"
            val installation = "addon:fixture:$manifest"
            val streams = """{"streams":[
                {"url":"$base/$fault.mp4","behaviorHints":{"videoSize":400000000}},
                {"url":"$base/oversize.mp4","behaviorHints":{"videoSize":750000000}},
                {"url":"$base/good.mp4","behaviorHints":{"videoSize":${video.size},"filename":"Show.S01E02.mp4"},
                 "subtitles":[{"url":"$base/captions.srt","lang":"en","label":"English"}]}
            ]}""".toByteArray()
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: SocketException) { break }
                    thread(isDaemon = true) {
                        socket.use {
                            val input = it.getInputStream().bufferedReader()
                            val path = input.readLine()?.split(' ')?.getOrNull(1) ?: return@use
                            paths.add(path)
                            val headers = generateSequence { input.readLine() }.takeWhile(String::isNotEmpty).toList()
                            val offset = headers.firstOrNull { header -> header.startsWith("Range:", true) }
                                ?.substringAfter("bytes=")?.substringBefore("-")?.toIntOrNull()
                            when {
                                path.startsWith("/stream/series/") -> {
                                    lookupAt.set(SystemClock.elapsedRealtime())
                                    it.respond("application/json", streams)
                                }
                                path == "/starved.mp4" -> it.respond("video/mp4", video, offset, starved = true)
                                path == "/good.mp4" -> it.respond("video/mp4", video, offset)
                                path == "/captions.srt" -> it.respond("application/x-subrip", captions)
                                path == "/hang.mp4" -> Thread.sleep(25_000)
                                path == "/expired.mp4" -> {
                                    headers.firstOrNull { header -> header.startsWith("User-Agent:", true) }
                                        ?.let(rejectedAgents::add)
                                    it.respond("text/plain", byteArrayOf(), forbidden = true)
                                }
                                else -> it.respond("text/plain", byteArrayOf(), missing = true)
                            }
                        }
                    }
                }
            }
            runBlocking {
                // Two configurations of the same manifest. A general re-search would contact both.
                for ((name, url) in listOf("Dom" to dom, "Akademik" to manifest)) {
                    AddonRepository.installWithTrackingConsent(
                        AddonManifest(
                            "fixture", name, "Local fixture", "1.0.0",
                            resources = listOf(AddonResource("stream", listOf("series"))),
                            types = listOf("series"), transportUrl = url,
                        ),
                    )
                }
            }
            try {
                val installed = AddonRepository.uiState.value.addons.map { it.manifestUrl }
                assertTrue(installed.containsAll(listOf(dom, manifest)))
                PlayerSettingsRepository.setAndroidPlaybackEngine(AndroidPlaybackEngine.ExoPlayer)
                PlayerSettingsRepository.setStreamAutoPlayFallbackOnFailure(true)
                PlayerSettingsRepository.setStreamAutoPlayFallbackStartupTimeoutSeconds(5)
                // The default Media3 canvas has no text semantics. A background enables
                // Nuvio's styled renderer so the test can assert the visible English cue.
                PlayerSettingsRepository.setSubtitleStyle(
                    SubtitleStyleState(backgroundColor = Color.Black.copy(alpha = 0.6f), useForcedSubtitles = false),
                )
                compose.setContent {
                    NuvioTheme {
                        PlayerScreen(
                            profileId = 1, title = "Fixture", sourceUrl = "$base/$fault.mp4",
                            providerName = "Akademik", providerAddonId = installation, streamTitle = "First",
                            streamSubtitle = null, onBack = {}, seasonNumber = 1, episodeNumber = 2,
                            contentType = "series", videoId = "fixture:1:2", parentMetaId = "fixture",
                            parentMetaType = "series", initialPositionMs = 2_500,
                            stream = StreamItem(
                                url = "$base/$fault.mp4", addonName = "Akademik", addonId = installation,
                                behaviorHints = StreamBehaviorHints(videoSize = 400_000_000),
                            ),
                        )
                    }
                }
                if (outage) {
                    compose.waitUntil(10_000) {
                        compose.onAllNodesWithText("Waiting for connection", substring = true)
                            .fetchSemanticsNodes().isNotEmpty()
                    }
                    assertTrue(paths.toString(), paths.toList() == listOf("/dead.mp4"))
                    android.util.Log.i("FailoverFixture", "Waiting for emulator connectivity")
                }
                val cue = if (fault == "starved") "A longer line" else "First caption"
                compose.waitUntil(35_000) {
                    compose.onAllNodesWithText(cue, substring = true).fetchSemanticsNodes().isNotEmpty()
                }
                if (fault == "starved") {
                    // A startup timeout would issue the search after 5 s. A restart from 2.5 s
                    // would take at least 5.5 s after the search to reach the second cue.
                    assertTrue("Expected a mid-play stall", lookupAt.get() - startedAt >= 12_000)
                    assertTrue("Expected resume near 9 s", SystemClock.elapsedRealtime() - lookupAt.get() < 5_500)
                } else if (fault == "expired") {
                    // Nuvio already retries a rejected browser User-Agent once with its own.
                    assertTrue(paths.toString(), paths.count { it == "/expired.mp4" } == 2)
                    assertTrue(rejectedAgents.toString(), rejectedAgents.distinct().size == 2)
                } else {
                    val expected = if (outage) 2 else 1
                    assertTrue(paths.toString(), paths.count { it == "/$fault.mp4" } == expected)
                }
                assertTrue(paths.toString(), paths.none { it.startsWith("/dom/") })
                val searches = paths.filter { it.startsWith("/stream/") }
                assertTrue(paths.toString(), searches == listOf("/stream/series/fixture%3A1%3A2.json"))
                assertTrue(paths.toString(), paths.contains("/good.mp4") && "/oversize.mp4" !in paths)
            } finally {
                android.util.Log.i("FailoverFixture", paths.toString())
                AddonRepository.removeAddon(manifest)
                AddonRepository.removeAddon(dom)
            }
        }
    }

    private fun Socket.respond(
        type: String, data: ByteArray, offset: Int? = null, missing: Boolean = false,
        forbidden: Boolean = false, starved: Boolean = false,
    ) {
        val start = offset ?: 0
        val response = if (forbidden) "403 Forbidden" else if (missing) "404 Not Found" else if (offset != null) "206 Partial Content" else "200 OK"
        val output = getOutputStream()
        val headers = buildString {
            append("HTTP/1.1 $response\r\nContent-Type: $type\r\nAccept-Ranges: bytes\r\n")
            if (offset != null) append("Content-Range: bytes $start-${data.lastIndex}/${data.size}\r\n")
            append("Content-Length: ${data.size - start}\r\nConnection: close\r\n\r\n")
        }
        output.write(headers.toByteArray())
        // The fixture MP4 has its index first. Byte 23,100 is about nine seconds in.
        // Keep the socket alive but deliver too little to decode another frame.
        val end = if (starved) 23_100 else data.size
        output.write(data, start, (end - start).coerceAtLeast(0))
        output.flush()
        if (starved) {
            repeat(10) { index ->
                Thread.sleep(3_000)
                try {
                    output.write(data[end + index].toInt())
                    output.flush()
                } catch (_: SocketException) {
                    return
                }
            }
        }
    }
}
