package com.nuvio.app.core.auth

import android.app.Application
import androidx.startup.AppInitializer
import com.nuvio.app.core.build.AppFeaturePolicy
import com.nuvio.app.core.network.ServerCapabilities
import com.nuvio.app.core.network.ServerConfiguration
import com.nuvio.app.core.network.ServerConfigurationRepository
import com.nuvio.app.core.network.ServerConfigurationStorage
import com.nuvio.app.core.network.SupabaseProvider
import com.russhwolf.settings.SettingsInitializer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AccountSignInTest {
    @Test
    fun emailLoginTrimsAddressAndImportsTheSession() = withAccountService { service ->
        AuthRepository.signInWithEmail(" viewer@example.test ", "fixture password").getOrThrow()
        verifySession()
        assertEquals("viewer@example.test", service.email)
        assertEquals(1, service.requests.count { it == "/auth/v1/token" })
    }

    @Test
    fun rejectedEmailSignInShowsTheStatusWithoutReplayingThePassword() = withAccountService { service ->
        service.rejectEmail = true
        assertTrue(AuthRepository.signInWithEmail("viewer@example.test", "fixture password").isFailure)
        val message = AuthRepository.error.value.orEmpty()
        assertTrue("HTTP 400" in message, message)
        assertTrue("fixture password" !in message)
        assertEquals(1, service.requests.count { it == "/auth/v1/token" })
    }

    @Test
    fun approvedLinkImportsTheSession() = withAccountService { service ->
        DeviceLinkAuthRepository.start()
        val waiting = DeviceLinkAuthRepository.state.first { it is DeviceLinkAuthState.Waiting }
        assertEquals("ABC-123", (waiting as DeviceLinkAuthState.Waiting).code)
        verifySession()
        assertEquals(1, service.requests.count { it == "/functions/v1/tv-logins-exchange" })
    }

    @Test
    fun rejectedCodeRequestReportsTheStageWithoutLeakingThePayload() = withAccountService { service ->
        service.rejectStart = true
        DeviceLinkAuthRepository.start()
        val failure = DeviceLinkAuthRepository.state.first { it is DeviceLinkAuthState.Failed }
        assertEquals(DeviceLinkAuthState.Failed(DeviceLinkAuthFailure.Start, "HTTP 403"), failure)
        assertEquals(1, service.requests.size)
    }

    @Test
    fun diagnosticDoesNotIncludeNetworkExceptionMessage() = withAccountService {
        assertEquals("DNS lookup failed", IllegalStateException(UnknownHostException("private")).signInDiagnostic())
        val wrapped = io.github.jan.supabase.exceptions.HttpRequestException(
            "Unable to resolve host private", io.ktor.client.request.HttpRequestBuilder(),
        )
        assertEquals("DNS lookup failed", wrapped.signInDiagnostic())
    }

    private suspend fun verifySession() {
        val auth = AuthRepository.state.first { it is AuthState.Authenticated } as AuthState.Authenticated
        assertEquals("viewer@example.test", auth.email)
        assertTrue(!auth.isAnonymous)
    }

    private fun withAccountService(test: suspend (AccountService) -> Unit): Unit = runBlocking {
        assumeTrue(AppFeaturePolicy.customServerConnectionsEnabled)
        val context = RuntimeEnvironment.getApplication()
        AppInitializer.getInstance(context).initializeComponent(SettingsInitializer::class.java)
        AuthStorage.initialize(context)
        ServerConfigurationStorage.initialize(context)
        MockWebServer().use { server ->
            val service = AccountService()
            server.dispatcher = service
            server.start()
            val configuration = ServerConfiguration(
                backendUrl = server.url("/").toString().trimEnd('/'),
                publishableKey = "fixture",
                capabilities = ServerCapabilities(emailPasswordAuth = true, tvLogin = true),
                isCustom = true,
            )
            assertTrue(ServerConfigurationRepository.saveCustom(configuration))
            SupabaseProvider.reset()
            try {
                AuthRepository.reinitialize()
                withTimeout(12_000) { test(service) }
            } finally {
                DeviceLinkAuthRepository.cancel()
                AuthRepository.prepareForServerSwitch().getOrThrow()
                SupabaseProvider.reset()
                ServerConfigurationRepository.useOfficial()
            }
        }
    }

    private class AccountService : Dispatcher() {
        val requests = ConcurrentLinkedQueue<String>()
        @Volatile var rejectStart = false
        @Volatile var rejectEmail = false
        @Volatile var email: String? = null
        private val user = """{"id":"00000000-0000-4000-8000-000000000015","aud":"authenticated","email":"viewer@example.test","created_at":"2026-01-01T00:00:00Z"}"""
        private val session = """{"access_token":"test-access","refresh_token":"test-refresh","expires_in":3600,"token_type":"bearer","user":$user}"""

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.requestUrl?.encodedPath.orEmpty()
            requests.add(path)
            return when (path) {
                "/auth/v1/token" -> {
                    email = Json.parseToJsonElement(request.body.readUtf8()).jsonObject["email"]?.jsonPrimitive?.content
                    if (rejectEmail) {
                        json("""{"code":400,"error_code":"invalid_credentials","msg":"Invalid login credentials"}""")
                            .setResponseCode(400)
                    } else json(session)
                }
                "/auth/v1/user" -> json(user)
                "/rest/v1/rpc/start_device_login_session" -> if (rejectStart) {
                    json("""{"message":"private payload","code":"denied"}""").setResponseCode(403)
                } else {
                    json("""[{"device_code":"test","user_code":"ABC123","verification_uri_complete":"https://example.test/link","poll_interval_seconds":2}]""")
                }
                "/rest/v1/rpc/poll_tv_login_session" -> json("""[{"status":"approved"}]""")
                "/functions/v1/tv-logins-exchange" -> json(session)
                else -> json("{}").setResponseCode(404)
            }
        }

        private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
    }
}
