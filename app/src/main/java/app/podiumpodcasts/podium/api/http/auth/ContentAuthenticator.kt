package app.podiumpodcasts.podium.api.http.auth

import app.podiumpodcasts.podium.api.http.auth.AuthenticationRequiredException.Reason
import io.ktor.http.HttpHeaders
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED

/**
 * HTTP Basic authentication for podcast content (feeds, artwork, audio, downloads).
 *
 * Credentials are chosen per hop by that hop's host. Saved ones are attached by a network interceptor:
 * OkHttp builds redirects from the request before network interceptors ran, so they never reach another
 * hop. A 401 is answered by [authenticate], which retries only that hop; OkHttp drops its header on a
 * redirect to another host.
 */
class ContentAuthenticator(private val logins: LoginManager) : Authenticator {

    private val hopInterceptor = HopInterceptor()

    fun install(builder: OkHttpClient.Builder, policy: AuthPromptPolicy): OkHttpClient.Builder =
        builder
            .addInterceptor(CallInterceptor(policy))
            .addNetworkInterceptor(hopInterceptor)
            .authenticator(this)

    // Redirects and retries of a call keep its tag.
    private class AuthTag(
        val call: Call,
        val policy: AuthPromptPolicy,
        private val url: HttpUrl,
        private val urlCredentials: BasicCredentials?
    ) {
        /** Credentials from the URL apply to it and its same-host redirects (incl. the default http→https upgrade), never to other hosts. */
        fun urlCredentialsFor(url: HttpUrl) = urlCredentials.takeIf {
            url.host == this.url.host && (url.isHttps || !this.url.isHttps) &&
                (url.port == this.url.port || isDefaultHttpsUpgrade(url))
        }

        private fun isDefaultHttpsUpgrade(url: HttpUrl) =
            !this.url.isHttps && url.isHttps &&
                this.url.port == HttpUrl.defaultPort(this.url.scheme) && url.port == HttpUrl.defaultPort(url.scheme)
    }

    private class CallInterceptor(private val policy: AuthPromptPolicy) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val urlCredentials = request.url
                .takeIf { it.username.isNotEmpty() || it.password.isNotEmpty() }
                ?.let { BasicCredentials(it.username, it.password) }
            // Otherwise OkHttp would copy them into relative redirect targets.
            val url = request.url.newBuilder().username("").password("").build()

            return chain.proceed(
                request.newBuilder()
                    .url(url)
                    .tag(AuthTag::class.java, AuthTag(chain.call(), policy, url, urlCredentials))
                    .build()
            )
        }
    }

    private inner class HopInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val credentials = checkNotNull(request.tag(AuthTag::class.java)).urlCredentialsFor(request.url)
                ?: logins.savedCredentials(HostKey.of(request.url))

            return chain.proceed(
                // A header already present was set by authenticate() for this host.
                if(credentials == null || request.header(HttpHeaders.Authorization) != null) request
                else request.newBuilder().header(HttpHeaders.Authorization, credentials.header()).build()
            )
        }
    }

    override fun authenticate(route: Route?, response: Response): Request {
        // Only the headers are needed, and the connection shouldn't wait for the user.
        response.close()

        val request = response.request
        val tag = checkNotNull(request.tag(AuthTag::class.java))
        val host = HostKey.of(request.url)
        val sent = response.networkResponse?.request?.header(HttpHeaders.Authorization)
        val challenges = response.challenges()
        val basic = challenges.firstOrNull { it.scheme.equals("Basic", ignoreCase = true) }
        val failureReason = if(sent == null) Reason.LOGIN_REQUIRED else Reason.CREDENTIALS_REJECTED

        if(basic == null && challenges.isNotEmpty())
            throw AuthenticationRequiredException(host, Reason.UNSUPPORTED_SCHEME)
        if(basic == null || tag.urlCredentialsFor(request.url) != null)
            throw AuthenticationRequiredException(host, failureReason)

        val prior401s = generateSequence(response.priorResponse) { it.priorResponse }
            .count { it.code == HTTP_UNAUTHORIZED && HostKey.of(it.request.url) == host }

        return when(val answer = logins.request(host, basic.realm, sent, prior401s, tag.policy, tag.call::isCanceled)) {
            is AuthPromptAnswer.LogIn ->
                request.newBuilder().header(HttpHeaders.Authorization, answer.credentials.header()).build()

            AuthPromptAnswer.Cancel -> throw AuthenticationRequiredException(host, Reason.LOGIN_CANCELED)
            AuthPromptAnswer.Dismissed -> throw AuthenticationRequiredException(host, failureReason)
        }
    }
}
