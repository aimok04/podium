package app.podiumpodcasts.podium.api.http

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.MediaSession
import app.podiumpodcasts.podium.api.http.auth.AuthPromptPolicy
import app.podiumpodcasts.podium.api.http.auth.ContentAuthenticator
import app.podiumpodcasts.podium.api.http.auth.LoginManager
import app.podiumpodcasts.podium.api.rss.FetchPodcastClient
import coil3.ImageLoader
import coil3.network.ktor3.KtorNetworkFetcherFactory
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.Call
import okhttp3.OkHttpClient

/**
 * The HTTP stack for podcast content: feeds, downloads, artwork and streaming. Every client shares one
 * connection pool and the Basic auth logic; clients differ only in their [AuthPromptPolicy].
 * Sync and Apple search keep their own clients, so their 401s never reach the login prompt.
 */
@OptIn(UnstableApi::class)
class ContentHttp(
    private val logins: LoginManager,
    // Lazy, so creating this on the main thread doesn't build the client.
    private val baseClient: Lazy<OkHttpClient> = lazy { OkHttpClient() }
) {

    private val authenticator = ContentAuthenticator(logins)

    private val okHttpClients = AuthPromptPolicy.entries.associateWith { policy ->
        lazy {
            authenticator.install(baseClient.value.newBuilder(), policy)
                .addNetworkInterceptor(InsecureRedirectInterceptor)
                .build()
        }
    }

    private val ktorClients = AuthPromptPolicy.entries.associateWith { policy ->
        lazy {
            HttpClient(OkHttp) {
                // OkHttp follows redirects instead of Ktor, so the auth logic sees every hop.
                followRedirects = false
                engine {
                    preconfigured = okHttpClients.getValue(policy).value
                    config {
                        followRedirects(true)
                        followSslRedirects(true)
                    }
                }
            }
        }
    }

    fun ktor(policy: AuthPromptPolicy): HttpClient = ktorClients.getValue(policy).value

    /** For feeds the user just asked for (adding, refreshing, importing): resumes paused login prompts first. */
    fun userFeedClient(): FetchPodcastClient {
        logins.resume()
        return FetchPodcastClient(ktor(AuthPromptPolicy.PROMPT))
    }

    fun backgroundFeedClient() = FetchPodcastClient(ktor(AuthPromptPolicy.NEVER))

    // Artwork never prompts: an image is no reason to interrupt the user with a login dialog.
    fun imageLoaderBuilder(context: Context): ImageLoader.Builder =
        ImageLoader.Builder(context)
            .components { add(KtorNetworkFetcherFactory(httpClient = { ktor(AuthPromptPolicy.NEVER) })) }

    fun mediaDataSourceFactory(context: Context, policy: AuthPromptPolicy): DataSource.Factory =
        DefaultDataSource.Factory(
            context,
            OkHttpDataSource.Factory(Call.Factory { okHttpClients.getValue(policy).value.newCall(it) })
                // Podcast hosts tell apps apart by user agent: streams keep the platform's, not OkHttp's.
                .setUserAgent(System.getProperty("http.agent"))
        )

    /** Notification and media-browser artwork, which Media3 would otherwise fetch without credentials. */
    fun mediaBitmapLoader(context: Context): BitmapLoader =
        CacheBitmapLoader(
            DataSourceBitmapLoader.Builder(context)
                .setDataSourceFactory(mediaDataSourceFactory(context, AuthPromptPolicy.NEVER))
                .setMaximumOutputDimension(MediaSession.getBitmapDimensionLimit(context))
                .setMakeShared(true)
                .build()
        )

    companion object {
        @Volatile
        private var instance: ContentHttp? = null

        fun get(context: Context): ContentHttp = instance ?: synchronized(this) {
            instance ?: ContentHttp(LoginManager.get(context)).also { instance = it }
        }
    }
}
