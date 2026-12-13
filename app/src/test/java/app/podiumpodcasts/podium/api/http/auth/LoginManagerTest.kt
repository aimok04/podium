package app.podiumpodcasts.podium.api.http.auth

import app.podiumpodcasts.podium.api.http.AuthFixture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class LoginManagerTest {

    @get:Rule
    val fixture = AuthFixture()

    private val host = HostKey("https", "example.com", 443)
    private val login = BasicCredentials("alice", "s3cret")

    private val logins get() = fixture.logins

    @Test
    fun loginSavedSinceTheRequestWasSentIsReturnedWithoutAsking() {
        fixture.store.save(host, login)

        assertEquals(AuthPromptAnswer.LogIn(login), request(sent = null))
        assertNull(logins.current.value)
    }

    @Test
    fun answerIsSavedBeforeTheWaiterWakes() {
        val waiter = fixture.async { request() to fixture.store[host] }
        logins.answer(fixture.awaitPrompt(), AuthPromptAnswer.LogIn(login))

        assertEquals(AuthPromptAnswer.LogIn(login) to login, waiter.get(5, TimeUnit.SECONDS))
        // A request right after the answer finds the login instead of opening a second prompt.
        assertEquals(AuthPromptAnswer.LogIn(login), request())
    }

    @Test
    fun promptStaysWhileAnyWaiterRemainsAndIsDismissedWhenTheLastLeaves() {
        val firstCanceled = AtomicBoolean(false)
        val secondCanceled = AtomicBoolean(false)
        val secondJoined = CountDownLatch(1)

        val first = requestAsync(isCanceled = firstCanceled::get)
        val prompt = fixture.awaitPrompt()
        val second = requestAsync(isCanceled = {
            secondJoined.countDown()
            secondCanceled.get()
        })
        assertTrue(secondJoined.await(5, TimeUnit.SECONDS))

        firstCanceled.set(true)
        assertEquals(IOException::class.java, fixture.failure(first).javaClass)
        assertSame(prompt, logins.current.value)

        secondCanceled.set(true)
        assertEquals(IOException::class.java, fixture.failure(second).javaClass)
        assertNull(logins.current.value)

        // Dismissed, not canceled: the host isn't paused.
        requestAsync()
        fixture.awaitPrompt()
    }

    @Test
    fun openPromptsOutliveStoppedAndRecreatedUisAndAreDismissedAfterTheLastIsDestroyed() {
        val waiter = requestAsync()
        val prompt = fixture.awaitPrompt()

        // Recreation: the new activity is created before the old one's posted destroy runs.
        fixture.stopUi()
        fixture.destroyUi()
        fixture.createUi()
        fixture.runMainThread()
        assertSame(prompt, logins.current.value)

        fixture.destroyUi()
        assertSame(prompt, logins.current.value)
        fixture.runMainThread()
        assertEquals(AuthPromptAnswer.Dismissed, waiter.get(5, TimeUnit.SECONDS))
        assertNull(logins.current.value)
    }

    @Test
    fun promptsForSeveralHostsAreShownOneAfterAnother() {
        val other = HostKey("https", "other.example", 443)
        val otherLogin = BasicCredentials("bob", "pw")
        val otherQueued = CountDownLatch(1)

        val first = requestAsync()
        val prompt = fixture.awaitPrompt()
        val second = requestAsync(other, isCanceled = {
            otherQueued.countDown()
            false
        })
        assertTrue(otherQueued.await(5, TimeUnit.SECONDS))
        assertSame(prompt, logins.current.value)

        logins.answer(prompt, AuthPromptAnswer.LogIn(login))
        val next = fixture.awaitPrompt(after = prompt)
        assertEquals(other, next.host)
        logins.answer(next, AuthPromptAnswer.LogIn(otherLogin))

        assertEquals(AuthPromptAnswer.LogIn(login), first.get(5, TimeUnit.SECONDS))
        assertEquals(AuthPromptAnswer.LogIn(otherLogin), second.get(5, TimeUnit.SECONDS))
        assertNull(logins.current.value)
    }

    @Test
    fun interruptedWaiterLeavesThePromptAndKeepsItsInterruptFlag() {
        val outcome = CompletableFuture<Pair<Throwable?, Boolean>>()
        val waiter = Thread {
            val failure = runCatching { request() }.exceptionOrNull()
            outcome.complete(failure to Thread.currentThread().isInterrupted)
        }
        waiter.start()
        fixture.awaitPrompt()

        waiter.interrupt()

        val (failure, interrupted) = outcome.get(5, TimeUnit.SECONDS)
        assertEquals(InterruptedIOException::class.java, failure?.javaClass)
        assertTrue(interrupted)
        assertNull(logins.current.value)
    }

    @Test
    fun forgettingALoginResumesPromptsForItsHostOnly() {
        val other = HostKey("https", "other.example", 443)
        listOf(host, other).forEach { asked ->
            val canceled = requestAsync(asked)
            logins.answer(fixture.awaitPrompt(), AuthPromptAnswer.Cancel)
            assertEquals(AuthPromptAnswer.Cancel, canceled.get(5, TimeUnit.SECONDS))
        }
        assertEquals(AuthPromptAnswer.Dismissed, request(host))

        logins.forget(host)

        assertEquals(AuthPromptAnswer.Dismissed, request(other))
        requestAsync(host)
        assertEquals(host, fixture.awaitPrompt().host)
    }

    private fun request(
        host: HostKey = this.host,
        sent: String? = null,
        isCanceled: () -> Boolean = { false }
    ): AuthPromptAnswer =
        logins.request(host, null, sent, prior401s = 0, policy = AuthPromptPolicy.PROMPT, isCanceled = isCanceled)

    private fun requestAsync(
        host: HostKey = this.host,
        isCanceled: () -> Boolean = { false }
    ): Future<AuthPromptAnswer> = fixture.async { request(host, isCanceled = isCanceled) }
}
