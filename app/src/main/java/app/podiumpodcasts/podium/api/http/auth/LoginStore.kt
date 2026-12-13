package app.podiumpodcasts.podium.api.http.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.annotation.VisibleForTesting
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import app.podiumpodcasts.podium.utils.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

typealias Logins = Map<HostKey, BasicCredentials>

/**
 * Saved logins. Loading starts on creation and [logins] is null until it finished; [get], [save] and [remove]
 * wait for it. Changes apply in memory at once and are then written. The folder is excluded from cloud backup
 * and device transfer (res/xml/backup_rules.xml, data_extraction_rules.xml).
 */
class LoginStore @VisibleForTesting internal constructor(
    private val dataStore: DataStore<Logins>,
    scope: CoroutineScope
) {

    private val state = MutableStateFlow<Logins?>(null)

    val logins: StateFlow<Logins?> = state.asStateFlow()

    init {
        scope.launch {
            val stored = try {
                dataStore.data.first()
            } catch(e: IOException) {
                // Unreadable for now, not damaged (e.g. Keystore unavailable): never overwrite it this session.
                e.printStackTrace()
                state.value = emptyMap()
                return@launch
            }
            state.value = stored

            state.filterNotNull().dropWhile { it === stored }.collect { logins ->
                try {
                    dataStore.updateData { logins }
                } catch(e: IOException) {
                    // Still in memory; the next change writes again.
                    e.printStackTrace()
                }
            }
        }
    }

    operator fun get(host: HostKey): BasicCredentials? = loaded()[host]

    fun save(host: HostKey, credentials: BasicCredentials) = update(host) { credentials }

    /** With [only], removes the login only if it still is that one. */
    fun remove(host: HostKey, only: BasicCredentials? = null) =
        update(host) { current -> if(only == null || current == only) null else current }

    private fun update(host: HostKey, transform: (BasicCredentials?) -> BasicCredentials?) {
        synchronized(this) {
            val logins = loaded()
            val updated = transform(logins[host])
            state.value = if(updated == null) logins - host else logins + (host to updated)
        }
    }

    private fun loaded(): Logins = state.value ?: runBlocking { state.filterNotNull().first() }

    companion object {
        private const val FOLDER = "logins"
        private const val KEY_ALIAS = "logins"

        fun create(context: Context): LoginStore {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val key by lazy { keystoreKey(KEY_ALIAS) }
            return LoginStore(dataStore(File(context.filesDir, "$FOLDER/logins.bin"), scope) { key }, scope)
        }

        @VisibleForTesting
        internal fun dataStore(file: File, scope: CoroutineScope, secretKey: () -> SecretKey): DataStore<Logins> =
            DataStoreFactory.create(
                serializer = EncryptedLoginsSerializer(secretKey),
                // Wrong key (e.g. after a Keystore reset) or a damaged file: those logins are lost for good.
                corruptionHandler = ReplaceFileCorruptionHandler { emptyMap() },
                scope = scope,
                produceFile = { file }
            )
    }
}

private val TRANSFORMATION =
    "${KeyProperties.KEY_ALGORITHM_AES}/${KeyProperties.BLOCK_MODE_GCM}/${KeyProperties.ENCRYPTION_PADDING_NONE}"
private const val KEY_BITS = 256
private const val TAG_BITS = 128
private const val IV_BYTES = 12
private const val ANDROID_KEYSTORE = "AndroidKeyStore"

/** Non-exportable Android Keystore key for [TRANSFORMATION], created on first use. */
private fun keystoreKey(alias: String): SecretKey {
    val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }

    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
        init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .build()
        )
        generateKey()
    }
}

/** The file is the GCM IV followed by the sealed JSON. */
private class EncryptedLoginsSerializer(private val secretKey: () -> SecretKey) : Serializer<Logins> {

    override val defaultValue: Logins = emptyMap()

    override suspend fun readFrom(input: InputStream): Logins {
        val bytes = input.readBytes()
        try {
            val plain = keystore {
                Cipher.getInstance(TRANSFORMATION).run {
                    init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
                    doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
                }
            }
            return json.decodeFromString(ListSerializer(StoredLogin.serializer()), plain.decodeToString())
                .associate { it.key() to it.credentials() }
        } catch(e: AEADBadTagException) {
            // Wrong key (e.g. after a Keystore reset) or a damaged file.
            throw CorruptionException("Saved logins don't decrypt", e)
        } catch(e: IllegalArgumentException) {
            // Shorter than an IV, or not our JSON (SerializationException).
            throw CorruptionException("Saved logins are damaged", e)
        }
    }

    override suspend fun writeTo(t: Logins, output: OutputStream) {
        val plain = json.encodeToString(
            ListSerializer(StoredLogin.serializer()),
            t.map { (host, credentials) -> StoredLogin.of(host, credentials) }
        ).encodeToByteArray()

        output.write(keystore {
            val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, secretKey()) }
            cipher.iv + cipher.doFinal(plain)
        })
    }

    // Anything but a failed tag check becomes an IOException, which DataStore reports instead of replacing the
    // file: the Keystore reports most failures (an unavailable key too) as other GeneralSecurityExceptions.
    private inline fun <T> keystore(block: () -> T): T = try {
        block()
    } catch(e: AEADBadTagException) {
        throw e
    } catch(e: GeneralSecurityException) {
        throw IOException("Keystore unavailable", e)
    } catch(e: ProviderException) {
        throw IOException("Keystore unavailable", e)
    }
}

@Serializable
private data class StoredLogin(
    val scheme: String,
    val host: String,
    val port: Int,
    val username: String,
    val password: String
) {
    fun key() = HostKey(scheme, host, port)

    fun credentials() = BasicCredentials(username, password)

    companion object {
        fun of(key: HostKey, credentials: BasicCredentials) =
            StoredLogin(key.scheme, key.host, key.port, credentials.username, credentials.password)
    }
}
