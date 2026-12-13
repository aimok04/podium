package app.podiumpodcasts.podium.api.http.auth

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Saved logins and the login prompts. Prompts go from network threads to the UI one dialog at a time; calls
 * for a host with an open prompt join it. A typed login is saved at once. After a Cancel the host isn't
 * asked about again until [resume], which user actions call.
 */
class LoginManager(
    private val store: LoginStore,
    private val mainThread: Executor = Executor { Handler(Looper.getMainLooper()).post(it) }
) {

    private class Pending(val prompt: AuthPrompt) {
        val answer = CompletableFuture<AuthPromptAnswer>()
        var waiters = 0
    }

    private val lock = Any()
    private val pending = LinkedHashMap<HostKey, Pending>()
    private val paused = HashSet<HostKey>()
    private var liveUis = 0
    private var startedUis = 0

    private val _current = MutableStateFlow<AuthPrompt?>(null)
    val current: StateFlow<AuthPrompt?> = _current.asStateFlow()

    /** Null until loaded. */
    val savedLogins: Flow<List<SavedLogin>?> = store.logins.map { logins ->
        logins?.map { (host, credentials) -> SavedLogin(host, credentials.username) }
            ?.sortedBy { it.host.displayName }
    }

    /**
     * For the activity hosting the prompt dialog. New prompts need a started UI; open ones outlive a stop
     * and are dismissed with the last UI.
     */
    val uiLifecycle = object : DefaultLifecycleObserver {
        override fun onCreate(owner: LifecycleOwner) {
            synchronized(lock) { liveUis++ }
        }

        override fun onStart(owner: LifecycleOwner) {
            synchronized(lock) { startedUis++ }
        }

        override fun onStop(owner: LifecycleOwner) {
            synchronized(lock) { startedUis-- }
        }

        // Posted, so an activity replacing this one (recreation, a CLEAR_TASK launch) is counted first.
        override fun onDestroy(owner: LifecycleOwner) = mainThread.execute {
            val orphaned = synchronized(lock) { if(--liveUis > 0) emptyList() else pending.values.toList() }
            orphaned.forEach { resolve(it, AuthPromptAnswer.Dismissed) }
        }
    }

    /** Never on the main thread before [savedLogins] loaded. */
    fun savedCredentials(host: HostKey): BasicCredentials? = store[host]

    fun resume() {
        synchronized(lock) { paused.clear() }
    }

    // A prompt or saved-login list exists only once the store loaded, so answer() and forget() never wait for it.
    fun answer(prompt: AuthPrompt, answer: AuthPromptAnswer) {
        synchronized(lock) { pending[prompt.host]?.takeIf { it.prompt == prompt } }
            ?.let { resolve(it, answer) }
    }

    /** Deleting a login also resumes prompts for its host. */
    fun forget(host: HostKey) {
        store.remove(host)
        synchronized(lock) { paused -= host }
    }

    /**
     * A login saved since [sent] went out, returned at once; otherwise the user's answer if [policy] and the
     * state allow a prompt. [prior401s] counts this call's earlier 401s from [host].
     * Never runs on the main thread: Android forbids network I/O there.
     */
    fun request(
        host: HostKey,
        realm: String?,
        sent: String?,
        prior401s: Int,
        policy: AuthPromptPolicy,
        isCanceled: () -> Boolean
    ): AuthPromptAnswer {
        val answer = synchronized(lock) {
            val saved = store[host]
            // This call retried with it, so it was typed moments ago: a typo, not a stale login.
            if(saved != null && saved.header() == sent && prior401s > 0) store.remove(host, only = saved)

            when {
                saved != null && saved.header() != sent -> answered(AuthPromptAnswer.LogIn(saved))
                policy == AuthPromptPolicy.NEVER -> answered(AuthPromptAnswer.Dismissed)
                // Paused, so a caller's own retry (Media3 retries failed loads) doesn't start over.
                prior401s >= MAX_PROMPTS -> answered(AuthPromptAnswer.Dismissed).also { paused += host }
                host !in pending && (host in paused || startedUis == 0) -> answered(AuthPromptAnswer.Dismissed)
                else -> pending.getOrPut(host) {
                    Pending(AuthPrompt(UUID.randomUUID().toString(), host, realm, sent != null, saved?.username))
                }.also {
                    it.waiters++
                    if(_current.value == null) _current.value = it.prompt
                }.answer
            }
        }
        return await(host, answer, isCanceled)
    }

    private fun answered(answer: AuthPromptAnswer): Future<AuthPromptAnswer> = CompletableFuture.completedFuture(answer)

    private fun await(host: HostKey, answer: Future<AuthPromptAnswer>, isCanceled: () -> Boolean): AuthPromptAnswer {
        while(!isCanceled()) {
            try {
                return answer.get(CANCEL_POLL_MILLIS, TimeUnit.MILLISECONDS)
            } catch(e: TimeoutException) {
                continue
            } catch(e: InterruptedException) {
                leave(host, answer)
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Interrupted while waiting for login")
            }
        }
        leave(host, answer)
        throw IOException("Canceled")
    }

    private fun leave(host: HostKey, answer: Future<AuthPromptAnswer>) {
        synchronized(lock) {
            val entry = pending[host]?.takeIf { it.answer === answer } ?: return
            if(--entry.waiters == 0) close(entry, AuthPromptAnswer.Dismissed)
        }
    }

    private fun resolve(entry: Pending, answer: AuthPromptAnswer) {
        if(synchronized(lock) { close(entry, answer) }) entry.answer.complete(answer)
    }

    /** Under [lock]; false if [entry] was already closed. */
    private fun close(entry: Pending, answer: AuthPromptAnswer): Boolean {
        val host = entry.prompt.host
        if(pending[host] !== entry) return false

        pending.remove(host)
        when(answer) {
            is AuthPromptAnswer.LogIn -> store.save(host, answer.credentials)
            AuthPromptAnswer.Cancel -> paused += host
            AuthPromptAnswer.Dismissed -> Unit
        }
        _current.value = pending.values.firstOrNull()?.prompt
        return true
    }

    companion object {
        private const val CANCEL_POLL_MILLIS = 200L

        // Prompts per host and call: the first, and one more after a rejected login.
        private const val MAX_PROMPTS = 2

        @Volatile
        private var instance: LoginManager? = null

        fun get(context: Context): LoginManager = instance ?: synchronized(this) {
            instance ?: LoginManager(LoginStore.create(context.applicationContext)).also { instance = it }
        }
    }
}
