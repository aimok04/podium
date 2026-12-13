package app.podiumpodcasts.podium.api.http.auth

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class HostKeyTest {

    @Test
    fun urlsShareAKeyOnlyWithTheSameSchemeHostAndPort() {
        val feed = HostKey.of("https://example.com/feed.xml".toHttpUrl())

        assertEquals(feed, HostKey.of("https://user:pw@example.com:443/episode.mp3?t=1".toHttpUrl()))
        assertNotEquals(feed, HostKey.of("http://example.com/feed.xml".toHttpUrl()))
        assertNotEquals(feed, HostKey.of("https://example.com:8443/feed.xml".toHttpUrl()))
        assertNotEquals(HostKey.of("https://example.com:8080/".toHttpUrl()), HostKey.of("http://example.com:8080/".toHttpUrl()))
    }

    @Test
    fun displayNameOmitsOnlyTheSchemesDefaultPortMarksHttpAndBracketsIpv6() {
        assertEquals("example.com", HostKey("https", "example.com", 443).displayName)
        assertEquals("example.com:80", HostKey("https", "example.com", 80).displayName)
        assertEquals("http://example.com", HostKey("http", "example.com", 80).displayName)
        assertEquals("http://example.com:443", HostKey("http", "example.com", 443).displayName)
        assertEquals("[2001:db8::1]:8443", HostKey("https", "2001:db8::1", 8443).displayName)
        assertEquals("[::1]", HostKey("https", "::1", 443).displayName)
    }
}
