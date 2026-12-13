package app.podiumpodcasts.podium.utils

import android.content.Context
import app.podiumpodcasts.podium.R
import app.podiumpodcasts.podium.api.http.InsecureRedirectException
import app.podiumpodcasts.podium.api.http.auth.AuthenticationRequiredException
import app.podiumpodcasts.podium.api.http.auth.AuthenticationRequiredException.Reason

private inline fun <reified T : Throwable> Throwable.findCause(): T? =
    generateSequence(this) { it.cause }
        .filterIsInstance<T>()
        .firstOrNull()

/** The string resource explaining this failure and its host argument; null if there is none. */
internal fun Throwable.userMessageResource(): Pair<Int, String>? {
    findCause<InsecureRedirectException>()?.let {
        return R.string.error_insecure_redirect to it.host.displayName
    }

    val auth = findCause<AuthenticationRequiredException>() ?: return null
    return when(auth.reason) {
        Reason.LOGIN_REQUIRED -> R.string.error_auth_login_required
        Reason.LOGIN_CANCELED -> R.string.error_auth_login_canceled
        Reason.CREDENTIALS_REJECTED -> R.string.error_auth_credentials_rejected
        Reason.UNSUPPORTED_SCHEME -> R.string.error_auth_unsupported_scheme
    } to auth.host.displayName
}

fun Throwable.userMessage(context: Context): String =
    userMessageResource()?.let { (resource, host) -> context.getString(resource, host) } ?: toString()
