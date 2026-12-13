package app.podiumpodcasts.podium.utils

import app.podiumpodcasts.podium.R
import app.podiumpodcasts.podium.api.http.InsecureRedirectException
import app.podiumpodcasts.podium.api.http.auth.AuthenticationRequiredException
import app.podiumpodcasts.podium.api.http.auth.AuthenticationRequiredException.Reason
import app.podiumpodcasts.podium.api.http.auth.HostKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class ErrorMessageTest {

    @Test
    fun failureIsFoundInTheCauseChainAndNamesTheHostForPeople() {
        val wrapped = Exception("feed", AuthenticationRequiredException(HostKey("https", "::1", 8443), Reason.LOGIN_REQUIRED))

        assertEquals(R.string.error_auth_login_required to "[::1]:8443", wrapped.userMessageResource())
    }

    @Test
    fun insecureRedirectHasItsOwnMessage() {
        assertEquals(
            R.string.error_insecure_redirect to "http://example.com",
            InsecureRedirectException(HostKey("http", "example.com", 80)).userMessageResource()
        )
    }

    @Test
    fun otherFailuresHaveNoMessage() {
        assertNull(IOException("timeout").userMessageResource())
    }
}
