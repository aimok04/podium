package app.podiumpodcasts.podium.api.http.auth

import okhttp3.Credentials
import okhttp3.HttpUrl
import java.io.IOException

/** Logins and paused prompts are per scheme, host and port: HTTPS and unencrypted HTTP never share one. */
data class HostKey(val scheme: String, val host: String, val port: Int) {

    val isHttps get() = scheme == "https"

    private val bracketedHost get() = if(':' in host) "[$host]" else host

    val displayName: String
        get() = buildString {
            if(!isHttps) append("$scheme://")
            append(bracketedHost)
            if(port != HttpUrl.defaultPort(scheme)) append(":$port")
        }

    override fun toString() = "$scheme://$bracketedHost:$port"

    companion object {
        // HttpUrl.host is already lowercased, IDN-encoded (punycode) and IPv6 without brackets.
        fun of(url: HttpUrl) = HostKey(url.scheme, url.host, url.port)
    }
}

data class BasicCredentials(val username: String, val password: String) {

    fun header(): String = Credentials.basic(username, password, Charsets.UTF_8)

    override fun toString() = "BasicCredentials(username=$username, password=***)"

    companion object {
        // RFC 7617: the user-id and password are joined with a colon.
        fun isValidUsername(username: String) = ':' !in username
    }
}

data class SavedLogin(val host: HostKey, val username: String)

enum class AuthPromptPolicy {
    /** Something the user is waiting for: adding, refreshing or importing podcasts, playback. */
    PROMPT,

    /** Artwork and background work (updates, downloads, sync): saved logins only. */
    NEVER
}

data class AuthPrompt(
    /** Unique across processes, so state saved for one prompt is never restored into another. */
    val id: String,
    val host: HostKey,
    val realm: String?,
    val previousRejected: Boolean,
    val username: String?
) {
    val unencrypted get() = !host.isHttps
}

sealed interface AuthPromptAnswer {
    data class LogIn(val credentials: BasicCredentials) : AuthPromptAnswer

    /** The user declined: no more prompts for the host until a user action. */
    data object Cancel : AuthPromptAnswer

    /** No answer from the user: no prompt could be shown, or it closed with the last UI. */
    data object Dismissed : AuthPromptAnswer
}

class AuthenticationRequiredException(
    val host: HostKey,
    val reason: Reason
) : IOException("Authentication required for $host: $reason") {

    enum class Reason {
        LOGIN_REQUIRED,
        LOGIN_CANCELED,
        CREDENTIALS_REJECTED,
        UNSUPPORTED_SCHEME
    }
}
