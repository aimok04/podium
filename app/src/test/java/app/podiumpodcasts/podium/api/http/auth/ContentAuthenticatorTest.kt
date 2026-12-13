package app.podiumpodcasts.podium.api.http.auth

import app.podiumpodcasts.podium.api.http.AuthFixture
import app.podiumpodcasts.podium.api.http.TestServers
import app.podiumpodcasts.podium.api.http.auth.AuthPromptPolicy.NEVER
import app.podiumpodcasts.podium.api.http.auth.AuthPromptPolicy.PROMPT
import app.podiumpodcasts.podium.api.http.auth.AuthenticationRequiredException.Reason
import app.podiumpodcasts.podium.api.http.hostKey
import app.podiumpodcasts.podium.api.http.ok
import app.podiumpodcasts.podium.api.http.protectedBy
import app.podiumpodcasts.podium.api.http.redirect
import app.podiumpodcasts.podium.api.http.unauthorized
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.net.ProtocolException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

class ContentAuthenticatorTest {

    @get:Rule
    val fixture = AuthFixture()

    @get:Rule
    val servers = TestServers()

    private val good = BasicCredentials("alice", "s3cret")
    private val stale = BasicCredentials("alice", "old")
    private val wrong = BasicCredentials("alice", "typo")

    private val store get() = fixture.store
    private val logins get() = fixture.logins

    @Test
    fun savedCredentialsAreSentPreemptively() {
        val server = servers.https(protectedBy(good))
        store.save(server.hostKey(), good)

        execute(NEVER, server.url("/feed")).use { assertEquals(200, it.code) }

        assertEquals(1, server.requestCount)
        assertEquals(good.header(), server.takeRequest().headers["Authorization"])
    }

    @Test
    fun loginIsNeverSentToTheOtherSchemeOnTheSameHostAndPort() {
        val plain = servers.http { ok() }
        val secure = servers.https { ok() }
        store.save(plain.hostKey().copy(scheme = "https"), good)
        store.save(secure.hostKey().copy(scheme = "http"), good)

        execute(NEVER, plain.url("/feed")).use { assertEquals(200, it.code) }
        execute(NEVER, secure.url("/feed")).use { assertEquals(200, it.code) }

        assertNull(plain.takeRequest().headers["Authorization"])
        assertNull(secure.takeRequest().headers["Authorization"])
    }

    @Test
    fun firstContactAsksWithHostAndRealmAndSavesTheLogin() {
        val server = servers.https(protectedBy(good))

        val call = executeAsync(PROMPT, server.url("/feed"))
        val prompt = fixture.awaitPrompt()
        assertEquals(server.hostKey(), prompt.host)
        assertEquals("Feeds", prompt.realm)
        assertFalse(prompt.unencrypted)
        assertFalse(prompt.previousRejected)
        assertNull(prompt.username)
        logins.answer(prompt, AuthPromptAnswer.LogIn(good))

        call.get(5, TimeUnit.SECONDS).use { assertEquals(200, it.code) }
        assertEquals(good, store[server.hostKey()])
        assertNull(server.takeRequest().headers["Authorization"])
        assertEquals(good.header(), server.takeRequest().headers["Authorization"])
    }

    @Test
    fun rejectedTypedLoginIsRemovedAndAskedForOnceMore() {
        val server = servers.https(protectedBy(good))

        val call = executeAsync(PROMPT, server.url("/feed"))
        val first = fixture.awaitPrompt()
        logins.answer(first, AuthPromptAnswer.LogIn(wrong))

        val second = fixture.awaitPrompt(after = first)
        assertTrue(second.previousRejected)
        assertEquals("alice", second.username)
        assertNull(store[server.hostKey()])
        logins.answer(second, AuthPromptAnswer.LogIn(good))

        call.get(5, TimeUnit.SECONDS).use { assertEquals(200, it.code) }
        assertEquals(good, store[server.hostKey()])
    }

    @Test
    fun secondRejectedLoginFailsWithoutThirdPromptAndPausesTheHostUntilResumed() {
        val server = servers.https(protectedBy(good))

        val call = executeAsync(PROMPT, server.url("/a.mp3"))
        val first = fixture.awaitPrompt()
        logins.answer(first, AuthPromptAnswer.LogIn(wrong))
        logins.answer(fixture.awaitPrompt(after = first), AuthPromptAnswer.LogIn(wrong))

        assertEquals(Reason.CREDENTIALS_REJECTED, fixture.authFailure(call).reason)
        assertNull(logins.current.value)
        assertNull(store[server.hostKey()])

        // Media3 retries a failed load; the retry must not start the prompts over.
        assertEquals(Reason.LOGIN_REQUIRED, fixture.authFailure(executeAsync(PROMPT, server.url("/a.mp3"))).reason)
        assertNull(logins.current.value)

        logins.resume()
        val again = executeAsync(PROMPT, server.url("/a.mp3"))
        logins.answer(fixture.awaitPrompt(), AuthPromptAnswer.LogIn(good))
        again.get(5, TimeUnit.SECONDS).use { assertEquals(200, it.code) }
    }

    @Test
    fun cancelPausesTheHostThatAskedUntilResumed() {
        val cdn = servers.https(protectedBy(good))
        val origin = servers.https { redirect(cdn.url("/a.mp3")) }

        val call = executeAsync(PROMPT, origin.url("/a.mp3"))
        val prompt = fixture.awaitPrompt()
        assertEquals(cdn.hostKey(), prompt.host)
        logins.answer(prompt, AuthPromptAnswer.Cancel)

        val error = fixture.authFailure(call)
        assertEquals(Reason.LOGIN_CANCELED, error.reason)
        assertEquals(cdn.hostKey(), error.host)
        assertEquals(Reason.LOGIN_REQUIRED, fixture.authFailure(executeAsync(PROMPT, origin.url("/a.mp3"))).reason)
        assertNull(logins.current.value)

        logins.resume()
        val again = executeAsync(PROMPT, origin.url("/a.mp3"))
        logins.answer(fixture.awaitPrompt(), AuthPromptAnswer.LogIn(good))
        again.get(5, TimeUnit.SECONDS).use { assertEquals(200, it.code) }
    }

    @Test
    fun rejectedSavedLoginAsksWithItsUsernameAndIsReplaced() {
        val server = servers.https(protectedBy(good))
        store.save(server.hostKey(), stale)

        val call = executeAsync(PROMPT, server.url("/feed"))
        val prompt = fixture.awaitPrompt()
        assertTrue(prompt.previousRejected)
        assertEquals("alice", prompt.username)
        assertEquals(stale, store[server.hostKey()])
        logins.answer(prompt, AuthPromptAnswer.LogIn(good))

        call.get(5, TimeUnit.SECONDS).use { assertEquals(200, it.code) }
        assertEquals(good, store[server.hostKey()])
    }

    @Test
    fun neverPolicyUsesSavedLoginsButNeverAsks() {
        val server = servers.https(protectedBy(good))

        assertEquals(Reason.LOGIN_REQUIRED, fixture.authFailure(executeAsync(NEVER, server.url("/feed"))).reason)

        store.save(server.hostKey(), stale)
        assertEquals(Reason.CREDENTIALS_REJECTED, fixture.authFailure(executeAsync(NEVER, server.url("/feed"))).reason)
        assertEquals(stale, store[server.hostKey()])
        assertNull(logins.current.value)
    }

    @Test
    fun noPromptWithoutStartedUi() {
        val server = servers.https(protectedBy(good))
        fixture.stopUi()

        val error = fixture.authFailure(executeAsync(PROMPT, server.url("/feed")))

        assertEquals(Reason.LOGIN_REQUIRED, error.reason)
        assertNull(logins.current.value)
    }

    @Test
    fun stoppedUiKeepsTheOpenPromptButOpensNoNewOne() {
        val server = servers.https(protectedBy(good))
        val other = servers.https(protectedBy(good))

        val call = executeAsync(PROMPT, server.url("/feed"))
        val prompt = fixture.awaitPrompt()
        fixture.stopUi()

        assertSame(prompt, logins.current.value)
        assertEquals(Reason.LOGIN_REQUIRED, fixture.authFailure(executeAsync(PROMPT, other.url("/feed"))).reason)

        fixture.startUi()
        logins.answer(prompt, AuthPromptAnswer.LogIn(good))
        call.get(5, TimeUnit.SECONDS).use { assertEquals(200, it.code) }
    }

    @Test
    fun dismissedPromptFailsWithoutPausing() {
        val server = servers.https(protectedBy(good))

        val first = executeAsync(PROMPT, server.url("/a.mp3"))
        fixture.awaitPrompt()
        fixture.destroyUi()
        fixture.runMainThread()
        assertEquals(Reason.LOGIN_REQUIRED, fixture.authFailure(first).reason)

        fixture.createUi()
        val second = executeAsync(PROMPT, server.url("/a.mp3"))
        logins.answer(fixture.awaitPrompt(), AuthPromptAnswer.LogIn(good))
        second.get(5, TimeUnit.SECONDS).use { assertEquals(200, it.code) }
    }

    @Test
    fun concurrentRequestsShareOnePrompt() {
        val server = servers.https(protectedBy(good))

        val first = executeAsync(PROMPT, server.url("/1.mp3"))
        val second = executeAsync(PROMPT, server.url("/2.mp3"))
        logins.answer(fixture.awaitPrompt(), AuthPromptAnswer.LogIn(good))

        // A second prompt would block one of the calls until the timeout.
        first.get(5, TimeUnit.SECONDS).use { assertEquals(200, it.code) }
        second.get(5, TimeUnit.SECONDS).use { assertEquals(200, it.code) }
        assertNull(logins.current.value)
    }

    @Test
    fun canceledLastWaiterDismissesThePromptWithoutPausing() {
        val server = servers.https(protectedBy(good))
        val call = client(PROMPT).newCall(request(server.url("/a.mp3")))

        val future = fixture.async { call.execute() }
        fixture.awaitPrompt()
        call.cancel()

        assertEquals(IOException::class.java, fixture.failure(future).javaClass)
        assertTrue(call.isCanceled())
        assertNull(logins.current.value)

        val again = executeAsync(PROMPT, server.url("/a.mp3"))
        logins.answer(fixture.awaitPrompt(), AuthPromptAnswer.LogIn(good))
        again.get(5, TimeUnit.SECONDS).use { assertEquals(200, it.code) }
    }

    @Test
    fun typedLoginStaysSavedWhenTheServerAnswersWithAnotherError() {
        val server = servers.https { request ->
            if(request.headers["Authorization"] == good.header()) MockResponse.Builder().code(404).build()
            else unauthorized()
        }

        val call = executeAsync(PROMPT, server.url("/feed"))
        logins.answer(fixture.awaitPrompt(), AuthPromptAnswer.LogIn(good))

        call.get(5, TimeUnit.SECONDS).use { assertEquals(404, it.code) }
        assertEquals(good, store[server.hostKey()])
    }

    @Test
    fun onlyTheHopThatAnswered401IsRequestedAgain() {
        val cdn = servers.https(protectedBy(good))
        val origin = servers.https { redirect(cdn.url("/a.mp3")) }

        val call = executeAsync(PROMPT, origin.url("/a.mp3"))
        logins.answer(fixture.awaitPrompt(), AuthPromptAnswer.LogIn(good))

        call.get(5, TimeUnit.SECONDS).use { assertEquals(200, it.code) }
        assertEquals(1, origin.requestCount)
        assertEquals(2, cdn.requestCount)
    }

    @Test
    fun urlCredentialsAreNotReusedForOtherRequests() {
        val server = servers.https(protectedBy(good))
        val url = server.url("/feed").newBuilder().username("alice").password("s3cret").build()

        execute(NEVER, url).use { assertEquals(200, it.code) }
        assertEquals(good.header(), server.takeRequest().headers["Authorization"])
        assertNull(store[server.hostKey()])

        fixture.authFailure(executeAsync(NEVER, server.url("/other")))
        assertNull(server.takeRequest().headers["Authorization"])
    }

    @Test
    fun urlCredentialsFollowASameHostRedirect() {
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val server = servers.https { request ->
            requests += request
            if(request.url.encodedPath == "/feed") redirect("/moved") else ok()
        }
        val url = server.url("/feed").newBuilder().username("alice").password("s3cret").build()

        execute(NEVER, url).use { assertEquals(200, it.code) }

        assertEquals(good.header(), requests[0].headers["Authorization"])
        assertEquals("/moved", requests[1].url.encodedPath)
        assertEquals(good.header(), requests[1].headers["Authorization"])
        assertNull(store[server.hostKey()])
    }

    @Test
    fun urlCredentialsDoNotFollowARedirectToAnotherPort() {
        val target = servers.https { ok() }
        val server = servers.https { redirect(target.url("/moved").toString()) }
        val url = server.url("/feed").newBuilder().username("alice").password("s3cret").build()

        execute(NEVER, url).use { assertEquals(200, it.code) }

        assertEquals(good.header(), server.takeRequest().headers["Authorization"])
        assertNull(target.takeRequest().headers["Authorization"])
    }

    @Test
    fun rejectedUrlCredentialsFailWithoutPromptAndAreStoredNowhere() {
        val server = servers.https(protectedBy(good))
        val url = server.url("/feed").newBuilder().username("mallory").password("nope").build()

        val error = fixture.authFailure(executeAsync(PROMPT, url))

        assertEquals(Reason.CREDENTIALS_REJECTED, error.reason)
        assertNull(logins.current.value)
        assertNull(store[server.hostKey()])
    }

    @Test
    fun urlCredentialsOverHttpAreSentWithoutAsking() {
        val server = servers.http(protectedBy(good))
        val url = server.url("/feed").newBuilder().username("alice").password("s3cret").build()

        execute(PROMPT, url).use { assertEquals(200, it.code) }

        assertNull(logins.current.value)
        assertNull(store[server.hostKey()])
    }

    @Test
    fun loginOverHttpWarnsThatItIsUnencryptedAndIsThenSentLikeAnyOther() {
        val server = servers.http(protectedBy(good))

        val call = executeAsync(PROMPT, server.url("/feed"))
        val prompt = fixture.awaitPrompt()
        assertTrue(prompt.unencrypted)
        logins.answer(prompt, AuthPromptAnswer.LogIn(good))
        call.get(5, TimeUnit.SECONDS).use { assertEquals(200, it.code) }

        execute(NEVER, server.url("/other")).use { assertEquals(200, it.code) }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun crossHostRedirectDoesNotLeakTypedOrSavedCredentials() {
        val cdnRequests = CopyOnWriteArrayList<RecordedRequest>()
        val cdn = servers.https { request ->
            cdnRequests += request
            ok()
        }
        val origin = servers.https(protectedBy(good) { redirect(cdn.url("/a.mp3")) })

        val typed = executeAsync(PROMPT, origin.url("/a.mp3"))
        logins.answer(fixture.awaitPrompt(), AuthPromptAnswer.LogIn(good))
        typed.get(5, TimeUnit.SECONDS).use { assertEquals(200, it.code) }

        execute(NEVER, origin.url("/a.mp3")).use { assertEquals(200, it.code) }

        assertEquals(3, origin.requestCount)
        assertEquals(2, cdnRequests.size)
        cdnRequests.forEach { assertNull(it.headers["Authorization"]) }
    }

    @Test
    fun redirectTargetGetsItsOwnHostCredentials() {
        val cdnLogin = BasicCredentials("cdn", "token")
        val cdn = servers.https(protectedBy(cdnLogin))
        val origin = servers.https { redirect(cdn.url("/a.mp3")) }
        store.save(origin.hostKey(), good)
        store.save(cdn.hostKey(), cdnLogin)

        execute(NEVER, origin.url("/a.mp3")).use { assertEquals(200, it.code) }

        assertEquals(good.header(), origin.takeRequest().headers["Authorization"])
        assertEquals(cdnLogin.header(), cdn.takeRequest().headers["Authorization"])
    }

    @Test
    fun unsupportedSchemeFailsWithoutPrompt() {
        val server = servers.https { unauthorized("Bearer realm=\"api\"") }

        val error = fixture.authFailure(executeAsync(PROMPT, server.url("/feed")))

        assertEquals(Reason.UNSUPPORTED_SCHEME, error.reason)
        assertNull(logins.current.value)
    }

    @Test
    fun endlessRedirectsBetweenProtectedHostsFailInsteadOfHanging() {
        lateinit var second: MockWebServer
        val first = servers.https(protectedBy(good) { redirect(second.url("/")) })
        second = servers.https(protectedBy(good) { redirect(first.url("/")) })

        val call = executeAsync(PROMPT, first.url("/"))
        val prompt = fixture.awaitPrompt()
        logins.answer(prompt, AuthPromptAnswer.LogIn(good))
        logins.answer(fixture.awaitPrompt(after = prompt), AuthPromptAnswer.LogIn(good))

        assertEquals(ProtocolException::class.java, fixture.failure(call).javaClass)
        assertNull(logins.current.value)
    }

    private fun client(policy: AuthPromptPolicy): OkHttpClient =
        ContentAuthenticator(logins).install(servers.trust(OkHttpClient.Builder()), policy).build()

    private fun request(url: HttpUrl) = Request.Builder().url(url).build()

    private fun execute(policy: AuthPromptPolicy, url: HttpUrl): Response =
        client(policy).newCall(request(url)).execute()

    private fun executeAsync(policy: AuthPromptPolicy, url: HttpUrl): Future<Response> =
        fixture.async { execute(policy, url) }
}
