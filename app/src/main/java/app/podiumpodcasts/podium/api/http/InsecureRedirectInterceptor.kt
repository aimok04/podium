package app.podiumpodcasts.podium.api.http

import app.podiumpodcasts.podium.api.http.auth.HostKey
import io.ktor.http.HttpHeaders
import okhttp3.Interceptor
import okhttp3.Response
import java.net.ProtocolException

// A ProtocolException, so OkHttp doesn't retry it as a connection failure.
class InsecureRedirectException(val host: HostKey) :
    ProtocolException("Refused redirect from HTTPS to unencrypted HTTP at $host")

/**
 * OkHttp has to follow HTTP to HTTPS redirects, which also lets it follow HTTPS to HTTP; this refuses only
 * that downgrade, so content requested over HTTPS never continues unencrypted.
 */
object InsecureRedirectInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if(!request.url.isHttps || !response.isRedirect) return response

        val target = response.header(HttpHeaders.Location)?.let(request.url::resolve)
        if(target == null || target.isHttps) return response

        response.close()
        throw InsecureRedirectException(HostKey.of(target))
    }
}
