package app.podiumpodcasts.podium.api.http

import app.podiumpodcasts.podium.api.http.auth.BasicCredentials
import app.podiumpodcasts.podium.api.http.auth.HostKey
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.rules.ExternalResource

/** MockWebServers closed after each test; HTTPS ones use a certificate that [trust] accepts. */
class TestServers : ExternalResource() {

    private val servers = mutableListOf<MockWebServer>()

    private val certificate = HeldCertificate.Builder()
        .addSubjectAlternativeName("localhost")
        .addSubjectAlternativeName("127.0.0.1")
        .build()

    private val serverCertificates = HandshakeCertificates.Builder()
        .heldCertificate(certificate)
        .build()

    private val clientCertificates = HandshakeCertificates.Builder()
        .addTrustedCertificate(certificate.certificate)
        .build()

    fun https(handler: (RecordedRequest) -> MockResponse) = start(handler, secure = true)

    fun http(handler: (RecordedRequest) -> MockResponse) = start(handler, secure = false)

    fun trust(builder: OkHttpClient.Builder): OkHttpClient.Builder =
        builder.sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager)

    private fun start(handler: (RecordedRequest) -> MockResponse, secure: Boolean) =
        MockWebServer().apply {
            if(secure) useHttps(serverCertificates.sslSocketFactory())
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = handler(request)
            }
            start()
            servers += this
        }

    override fun after() {
        servers.forEach { it.close() }
    }
}

fun ok(): MockResponse = MockResponse.Builder().code(200).body("ok").build()

fun redirect(location: Any): MockResponse =
    MockResponse.Builder().code(302).setHeader("Location", location).build()

fun unauthorized(challenge: String = "Basic realm=\"Feeds\""): MockResponse =
    MockResponse.Builder().code(401).setHeader("WWW-Authenticate", challenge).build()

fun protectedBy(
    accepted: BasicCredentials,
    onAccepted: () -> MockResponse = ::ok
): (RecordedRequest) -> MockResponse = { request ->
    if(request.headers["Authorization"] == accepted.header()) onAccepted() else unauthorized()
}

fun MockWebServer.hostKey() = HostKey.of(url("/"))
