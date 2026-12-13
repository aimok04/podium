package app.podiumpodcasts.podium.api.http

import androidx.datastore.core.DataStore
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.podiumpodcasts.podium.api.http.auth.AuthPrompt
import app.podiumpodcasts.podium.api.http.auth.AuthenticationRequiredException
import app.podiumpodcasts.podium.api.http.auth.LoginManager
import app.podiumpodcasts.podium.api.http.auth.LoginStore
import app.podiumpodcasts.podium.api.http.auth.Logins
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.rules.ExternalResource
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * A [LoginManager] over a fresh encrypted file with a started UI, plus threads and helpers to drive prompts.
 * Work the manager posts to the main thread runs on [runMainThread].
 */
class AuthFixture : ExternalResource() {

    val key = newKey()

    lateinit var file: File
        private set
    lateinit var store: LoginStore
        private set
    lateinit var logins: LoginManager
        private set

    private val threads = Executors.newCachedThreadPool()
    private val mainThread = ConcurrentLinkedQueue<Runnable>()
    private var scope: CoroutineScope? = null
    private lateinit var dataStore: DataStore<Logins>

    private val owner = object : LifecycleOwner {
        override val lifecycle: Lifecycle get() = throw UnsupportedOperationException()
    }

    override fun before() {
        file = File(Files.createTempDirectory("logins").toFile(), "logins.bin")
        openStore()
    }

    override fun after() {
        threads.shutdownNow()
        closeStore()
        file.parentFile?.deleteRecursively()
    }

    /**
     * Replaces [store] and [logins] with new ones over [file], with a started UI. The previous store is closed
     * first, as DataStore allows one per file.
     */
    fun openStore(awaitLoad: Boolean = true, secretKey: () -> SecretKey = { key }) {
        closeStore()
        val opening = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = opening
        dataStore = LoginStore.dataStore(file, opening, secretKey)
        store = LoginStore(dataStore, opening)
        logins = LoginManager(store) { mainThread.add(it) }
        createUi()
        startUi()

        if(awaitLoad) runBlocking { withTimeout(5_000) { store.logins.filterNotNull().first() } }
    }

    fun closeStore() {
        scope?.let { scope ->
            scope.cancel()
            runBlocking { scope.coroutineContext.job.join() }
        }
        scope = null
    }

    /** Whether [expected] is, or within [timeoutMillis] gets, written to [file]. */
    fun isStored(expected: Logins, timeoutMillis: Long = 5_000): Boolean = runBlocking {
        withTimeoutOrNull(timeoutMillis) {
            dataStore.data.first { it == expected }
            // data emits before the scratch file is renamed onto [file]; updates are serialized, so this one waits for it.
            dataStore.updateData { it }
        } != null
    }

    fun runMainThread() {
        while(true) mainThread.poll()?.run() ?: return
    }

    fun createUi() = logins.uiLifecycle.onCreate(owner)

    fun startUi() = logins.uiLifecycle.onStart(owner)

    fun stopUi() = logins.uiLifecycle.onStop(owner)

    fun destroyUi() = logins.uiLifecycle.onDestroy(owner)

    fun <T> async(block: () -> T): Future<T> = threads.submit<T>(block)

    fun awaitPrompt(after: AuthPrompt? = null): AuthPrompt = runBlocking {
        withTimeout(5_000) { logins.current.filterNotNull().first { it.id != after?.id } }
    }

    /** The failure of [call], which must fail within five seconds. */
    fun failure(call: Future<*>): Throwable {
        try {
            (call.get(5, TimeUnit.SECONDS) as? Closeable)?.close()
        } catch(e: ExecutionException) {
            return e.cause!!
        }
        throw AssertionError("Expected the call to fail")
    }

    fun authFailure(call: Future<*>): AuthenticationRequiredException =
        failure(call) as? AuthenticationRequiredException
            ?: throw AssertionError("Expected an authentication failure")

    companion object {
        fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }
}
