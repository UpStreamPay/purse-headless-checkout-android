package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenFrameTest {

    @Test
    fun `the host page's own origin, the target's origin and the Payment API hosts are allowed`() {
        val target = "https://3ds-acs.test.modirum.com/mdpayacs/3ds-method"
        assertTrue(FrameOrigins.isAllowed(FrameOrigins.HOST_ORIGIN, target))
        assertTrue(FrameOrigins.isAllowed("https://3ds-acs.test.modirum.com", target))
        assertTrue(FrameOrigins.isAllowed("https://api.purse-test.com", target))
        assertTrue(FrameOrigins.isAllowed("https://api.purse-live.com", target))
    }

    @Test
    fun `any other origin is refused`() {
        val target = "https://centinelapistag.cardinalcommerce.com/V1/Cruise/Collect"
        assertFalse(FrameOrigins.isAllowed("https://evil.example", target))
        assertFalse("another port is another origin", FrameOrigins.isAllowed("https://centinelapistag.cardinalcommerce.com:8443", target))
        assertFalse("not a Purse API host", FrameOrigins.isAllowed("https://api.purse-test.com.evil.example", target))
        assertFalse(FrameOrigins.isAllowed("null", target))
        assertFalse(FrameOrigins.isAllowed("", target))
    }

    @Test
    fun `only https URLs are posted to`() {
        assertTrue(FrameOrigins.isPostable("https://acs.example/creq"))
        assertFalse(FrameOrigins.isPostable("javascript:alert(1)"))
        assertFalse(FrameOrigins.isPostable("http://acs.example/creq"))
        assertFalse(FrameOrigins.isPostable("data:text/html,x"))
        assertFalse(FrameOrigins.isPostable("not a url"))
    }

    @Test
    fun `the host page cannot be broken out of by the URL or a field`() {
        val request = HiddenFrameRequest(
            url = "https://acs.example/m?x=\"</script><script>alert(1)</script>",
            fields = JSONObject().put("threeDSMethodData", "a'b\"c</script>"),
        )

        val page = HiddenFrameHost.page(request)

        assertEquals("the page has exactly its own script", 1, Regex("<script>").findAll(page).count())
        assertEquals(1, Regex("</script>").findAll(page).count())
    }

    @Test
    fun `navigation listening is written into the page only as a boolean`() {
        val request = HiddenFrameRequest(url = "https://acs.example", fields = JSONObject(), listenForNavigation = true)

        assertTrue(HiddenFrameHost.page(request).contains("var listenForNavigation = true;"))
    }
}
