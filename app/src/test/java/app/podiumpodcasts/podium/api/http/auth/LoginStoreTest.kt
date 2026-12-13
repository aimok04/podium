package app.podiumpodcasts.podium.api.http.auth

import app.podiumpodcasts.podium.api.http.AuthFixture
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.security.KeyStoreException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.IllegalBlockSizeException

class LoginStoreTest {

    @get:Rule
    val fixture = AuthFixture()

    private val host = HostKey("https", "example.com", 443)
    private val other = HostKey("http", "example.com", 443)
    private val login = BasicCredentials("alice", "s3cret")

    @Test
    fun storeIsEncryptedAndSurvivesReload() {
        fixture.store.save(host, login)
        fixture.store.save(other, login)
        assertTrue(fixture.isStored(mapOf(host to login, other to login)))

        assertFalse(String(fixture.file.readBytes(), Charsets.ISO_8859_1).contains("s3cret"))

        fixture.openStore()
        assertEquals(login, fixture.store[host])
        fixture.store.remove(host)
        assertTrue(fixture.isStored(mapOf(other to login)))

        fixture.openStore()
        assertEquals(mapOf(other to login), fixture.store.logins.value)
    }

    @Test
    fun conditionalRemoveKeepsANewerLogin() {
        val newer = BasicCredentials("alice", "new")
        fixture.store.save(host, newer)

        fixture.store.remove(host, only = login)

        assertEquals(newer, fixture.store[host])
    }

    @Test
    fun readsAndChangesBeforeTheLoadFinishedWaitAndApplyOnTopOfIt() {
        fixture.store.save(host, login)
        assertTrue(fixture.isStored(mapOf(host to login)))

        val keyReleased = CountDownLatch(1)
        fixture.openStore(awaitLoad = false) {
            keyReleased.await()
            fixture.key
        }
        val read = fixture.async { fixture.store[host] }
        val saved = fixture.async { fixture.store.save(other, login) }
        assertNull(fixture.store.logins.value)
        assertFalse(read.isDone || saved.isDone)

        keyReleased.countDown()

        assertEquals(login, read.get(5, TimeUnit.SECONDS))
        saved.get(5, TimeUnit.SECONDS)
        assertTrue(fixture.isStored(mapOf(host to login, other to login)))
    }

    @Test
    fun fileFromAnotherKeyIsReplacedWithNoLogins() {
        fixture.store.save(host, login)
        assertTrue(fixture.isStored(mapOf(host to login)))
        val before = fixture.file.readBytes()

        val otherKey = AuthFixture.newKey()
        fixture.openStore { otherKey }

        assertEquals(emptyMap<HostKey, BasicCredentials>(), fixture.store.logins.value)
        assertFalse(before.contentEquals(fixture.file.readBytes()))
    }

    @Test
    fun damagedFileIsReplacedWithNoLogins() {
        fixture.closeStore()
        fixture.file.writeBytes(byteArrayOf(42, 1, 2, 3))

        fixture.openStore()

        assertEquals(emptyMap<HostKey, BasicCredentials>(), fixture.store.logins.value)
        assertFalse(byteArrayOf(42, 1, 2, 3).contentEquals(fixture.file.readBytes()))
    }

    @Test
    fun keystoreFailureOtherThanATagMismatchKeepsTheFile() {
        fixture.store.save(host, login)
        assertTrue(fixture.isStored(mapOf(host to login)))
        val before = fixture.file.readBytes()

        fixture.openStore { throw IllegalBlockSizeException("Keystore operation failed") }

        assertEquals(emptyMap<HostKey, BasicCredentials>(), fixture.store.logins.value)
        assertArrayEquals(before, fixture.file.readBytes())
    }

    @Test
    fun fileUnreadableAtLoadIsNotOverwrittenThisSessionEvenOnceTheKeyIsBack() {
        fixture.store.save(host, login)
        assertTrue(fixture.isStored(mapOf(host to login)))
        val before = fixture.file.readBytes()

        val keyAvailable = AtomicBoolean(false)
        fixture.openStore { if(keyAvailable.get()) fixture.key else throw KeyStoreException("locked") }
        assertEquals(emptyMap<HostKey, BasicCredentials>(), fixture.store.logins.value)

        keyAvailable.set(true)
        fixture.store.save(other, login)

        assertEquals(mapOf(other to login), fixture.store.logins.value)
        // A write would show up within the second; absence can only be checked with a bound.
        assertFalse(fixture.isStored(mapOf(other to login), timeoutMillis = 1_000))
        assertArrayEquals(before, fixture.file.readBytes())
    }

    @Test
    fun failedWriteKeepsTheLoginInMemoryAndTheNextChangeWritesIt() {
        val keyAvailable = AtomicBoolean(true)
        val writeFailed = CountDownLatch(1)
        fixture.openStore {
            if(keyAvailable.get()) fixture.key else throw KeyStoreException("locked").also { writeFailed.countDown() }
        }

        keyAvailable.set(false)
        fixture.store.save(host, login)
        assertTrue(writeFailed.await(5, TimeUnit.SECONDS))
        assertEquals(login, fixture.store[host])

        keyAvailable.set(true)
        fixture.store.save(other, login)
        assertTrue(fixture.isStored(mapOf(host to login, other to login)))
    }
}
