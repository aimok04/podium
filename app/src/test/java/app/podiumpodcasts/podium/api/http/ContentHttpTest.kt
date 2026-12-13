package app.podiumpodcasts.podium.api.http

import app.podiumpodcasts.podium.api.http.auth.AuthPromptAnswer
import app.podiumpodcasts.podium.api.http.auth.AuthPromptPolicy
import app.podiumpodcasts.podium.api.http.auth.AuthenticationRequiredException.Reason
import app.podiumpodcasts.podium.api.http.auth.BasicCredentials
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit

class ContentHttpTest {

    @get:Rule
    val fixture = AuthFixture()

    @get:Rule
    val servers = TestServers()

    private val login = BasicCredentials("alice", "s3cret")

    private val http by lazy { ContentHttp(fixture.logins, lazyOf(servers.trust(OkHttpClient.Builder()).build())) }

    @Test
    fun ktorRedirectsAreFollowedByOkHttpSoEveryHopGetsItsOwnLogin() {
        val cdnLogin = BasicCredentials("cdn", "token")
        val cdn = servers.https(protectedBy(cdnLogin))
        val origin = servers.https(protectedBy(login) { redirect(cdn.url("/feed.xml")) })
        fixture.store.save(origin.hostKey(), login)
        fixture.store.save(cdn.hostKey(), cdnLogin)

        assertEquals("ok", get(AuthPromptPolicy.NEVER, origin.url("/feed.xml").toString()))
        assertEquals(login.header(), origin.takeRequest().headers["Authorization"])
        assertEquals(cdnLogin.header(), cdn.takeRequest().headers["Authorization"])
    }

    @Test
    fun ktorHandsUrlCredentialsToTheAuthLayerWithoutStoringThem() {
        val server = servers.https { request ->
            when {
                request.headers["Authorization"] != login.header() -> unauthorized()
                request.url.encodedPath == "/moved" -> ok()
                else -> redirect("/moved")
            }
        }
        val url = server.url("/feed.xml").newBuilder().username("alice").password("s3cret").build()

        assertEquals("ok", get(AuthPromptPolicy.NEVER, url.toString()))
        assertEquals(2, server.requestCount)
        assertNull(fixture.store[server.hostKey()])
    }

    @Test
    fun userFeedClientResumesPausedPromptsAndMayPrompt() {
        val server = servers.https(protectedBy(login))
        val url = server.url("/feed.xml").toString()

        val canceled = fixture.async { get(AuthPromptPolicy.PROMPT, url) }
        fixture.logins.answer(fixture.awaitPrompt(), AuthPromptAnswer.Cancel)
        assertEquals(Reason.LOGIN_CANCELED, fixture.authFailure(canceled).reason)
        assertEquals(Reason.LOGIN_REQUIRED, fixture.authFailure(fixture.async { get(AuthPromptPolicy.PROMPT, url) }).reason)

        val client = http.userFeedClient().client
        val again = fixture.async { runBlocking { client.get(url).bodyAsText() } }
        fixture.logins.answer(fixture.awaitPrompt(), AuthPromptAnswer.LogIn(login))
        assertEquals("ok", again.get(5, TimeUnit.SECONDS))
    }

    @Test
    fun httpsToHttpRedirectIsRefused() {
        val plain = servers.http { ok() }
        val secure = servers.https { redirect(plain.url("/a.mp3")) }

        val error = fixture.failure(fixture.async { get(AuthPromptPolicy.NEVER, secure.url("/a.mp3").toString()) })

        assertEquals(InsecureRedirectException::class.java, error.javaClass)
        assertEquals(plain.hostKey(), (error as InsecureRedirectException).host)
        assertEquals(0, plain.requestCount)
    }

    @Test
    fun httpToHttpsRedirectIsFollowed() {
        val secure = servers.https { ok() }
        val plain = servers.http { redirect(secure.url("/a.mp3")) }

        assertEquals("ok", get(AuthPromptPolicy.NEVER, plain.url("/a.mp3").toString()))
        assertEquals(1, secure.requestCount)
    }

    private fun get(policy: AuthPromptPolicy, url: String): String =
        runBlocking { http.ktor(policy).get(url).bodyAsText() }
}
