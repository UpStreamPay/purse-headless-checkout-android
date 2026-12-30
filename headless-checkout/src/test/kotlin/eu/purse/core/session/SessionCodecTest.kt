package eu.purse.core.session

import eu.purse.core.environment.PurseEnvironment
import eu.purse.core.payment.Method
import eu.purse.core.payment.Partner
import java.math.BigDecimal
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionCodecTest {

    @Test
    fun `decode parses a well-formed widget data blob`() {
        val params = SessionCodec.decode(TestSessions.widgetData())

        assertEquals("key-123", params.apiKey)
        assertEquals("https://api.purse-sandbox.com/payment/v1", params.apiUrl)
        assertEquals(PurseEnvironment.SANDBOX, params.environment)
        assertEquals("entity-1", params.entityId)
        assertEquals("session-123", params.paymentSession.id)
        // BigDecimal.equals() is scale-sensitive; org.json's Double-based tokenizer collapses
        // "4.80" to "4.8" before we ever see it (see JsonExtensions.kt's optBigDecimalOrNull doc),
        // so compare numerically via compareTo rather than asserting an exact scale.
        assertEquals(0, BigDecimal("4.80").compareTo(params.paymentSession.amount))
    }

    @Test
    fun `decode merges widget data three_ds_settings into the session`() {
        fun decodeWith(settings: String?): ThreeDsSettings? {
            val root = JSONObject(String(Base64.getDecoder().decode(TestSessions.widgetData())))
            settings?.let { root.put("three_ds_settings", JSONObject(it)) }
            return SessionCodec.decode(Base64.getEncoder().encodeToString(root.toString().toByteArray()))
                .paymentSession.threeDsSettings
        }

        val partner = decodeWith("""{"vendor":"PARTNER"}""")
        assertEquals("PARTNER", partner?.vendor)
        assertFalse("the PSP runs 3DS", partner!!.isPurseHosted)
        assertTrue("Purse runs 3DS", decodeWith("""{"vendor":"NETCETERA"}""")!!.isPurseHosted)
        assertNull(decodeWith(null))
    }

    @Test
    fun `decode keeps an APP session's app_sdk_configuration as the base64 Secure Fields reads`() {
        fun decodeWith(configuration: String?): AppSdkConfiguration? {
            val root = JSONObject(String(Base64.getDecoder().decode(TestSessions.widgetData())))
            configuration?.let { root.put("app_sdk_configuration", JSONObject(it)) }
            return SessionCodec.decode(Base64.getEncoder().encodeToString(root.toString().toByteArray()))
                .paymentSession.appSdkConfiguration
        }

        val decoded = decodeWith("""{"three_ds":{"vendor":"NETCETERA","sdk_api_key":"key-123"}}""")!!
        val document = JSONObject(String(Base64.getDecoder().decode(decoded.encoded)))
        assertEquals("key-123", document.getJSONObject("three_ds").getString("sdk_api_key"))
        assertEquals("NETCETERA", document.getJSONObject("three_ds").getString("vendor"))
        assertFalse("the key never shows in toString", decoded.toString().contains("key-123"))
        assertFalse(
            "nor in the session's",
            SessionCodec.decode(TestSessions.widgetData()).paymentSession.copy(appSdkConfiguration = decoded)
                .toString().contains("key-123"),
        )
        // A browser session, or an APP one without Purse 3DS, carries none.
        assertNull(decodeWith(null))
        assertNull(decodeWith("{}"))
    }

    @Test
    fun `decode parses the session-level vault tenant id`() {
        val params = SessionCodec.decode(TestSessions.widgetData())

        assertEquals("tenant-abc", params.paymentSession.vault?.vendorFrontData?.purse?.tenantId)
        assertEquals("merchant-xyz", params.paymentSession.vault?.vendorFrontData?.pciProxy?.merchantId)
    }

    @Test
    fun `decode preserves unknown partners and methods instead of dropping them`() {
        val session = """
            {
              "id": "session-456",
              "amount": 10,
              "currency_code": "EUR",
              "expiration_date": "2026-07-17T12:00:00Z",
              "protocols": {
                "some_future_psp": {
                  "some_future_method": {
                    "configurations": { "stable": true, "labels": [], "settings": {} }
                  }
                }
              }
            }
        """.trimIndent()

        val params = SessionCodec.decode(TestSessions.widgetData(paymentSessionJson = session))
        val partner = params.paymentSession.protocols.keys.single()
        val method = params.paymentSession.protocols.values.single().keys.single()

        assertEquals(Partner.Other("some_future_psp"), partner)
        assertEquals(Method.Other("some_future_method"), method)
    }

    @Test
    fun `decode throws for invalid base64`() {
        assertThrows(PurseSessionException.SessionMalformed::class.java) {
            SessionCodec.decode("not valid base64!!")
        }
    }

    @Test
    fun `decode throws for invalid JSON`() {
        val notJson = Base64.getEncoder().encodeToString("not json".toByteArray())
        assertThrows(PurseSessionException.SessionMalformed::class.java) {
            SessionCodec.decode(notJson)
        }
    }

    @Test
    fun `decode throws when payment_session is missing`() {
        val root = JSONObject().apply {
            put("api_key", "k")
            put("api_url", "u")
            put("environment", "sandbox")
            put("entity_id", "e")
        }
        val widgetData = Base64.getEncoder().encodeToString(root.toString().toByteArray())

        val exception = assertThrows(PurseSessionException.SessionMalformed::class.java) {
            SessionCodec.decode(widgetData)
        }
        assertTrue(exception.message!!.contains("payment_session"))
    }

    @Test
    fun `decode throws when id is missing from the session`() {
        val session = """
            { "currency_code": "EUR", "expiration_date": "2026-07-17T12:00:00Z", "protocols": {} }
        """.trimIndent()

        val exception = assertThrows(PurseSessionException.SessionMalformed::class.java) {
            SessionCodec.decode(TestSessions.widgetData(paymentSessionJson = session))
        }
        assertTrue(exception.message!!.contains("id"))
    }

    @Test
    fun `decode throws when expiration_date is missing from the session`() {
        val session = """
            { "id": "session-789", "currency_code": "EUR", "protocols": {} }
        """.trimIndent()

        val exception = assertThrows(PurseSessionException.SessionMalformed::class.java) {
            SessionCodec.decode(TestSessions.widgetData(paymentSessionJson = session))
        }
        assertTrue(exception.message!!.contains("expiration_date"))
    }

    @Test
    fun `decode throws for an unrecognized environment`() {
        assertThrows(PurseSessionException.SessionMalformed::class.java) {
            SessionCodec.decode(TestSessions.widgetData(environment = "not-a-real-tier"))
        }
    }

    @Test
    fun `decode throws when environment is missing`() {
        assertThrows(PurseSessionException.SessionMalformed::class.java) {
            SessionCodec.decode(TestSessions.widgetData(environment = null))
        }
    }

    @Test
    fun `decode does not crash on a session with no vault field at all`() {
        val session = """
            { "id": "session-000", "currency_code": "EUR", "expiration_date": "2026-07-17T12:00:00Z", "protocols": {} }
        """.trimIndent()

        val params = SessionCodec.decode(TestSessions.widgetData(paymentSessionJson = session))

        assertNull(params.paymentSession.vault)
        assertTrue(params.paymentSession.protocols.isEmpty())
    }

    @Test
    fun `decode parses a secondary integrated token with its uniqueness token and pin code`() {
        val session = """
            {
              "id": "session-789",
              "amount": 10,
              "currency_code": "EUR",
              "expiration_date": "2026-07-17T12:00:00Z",
              "protocols": {
                "illicado": {
                  "giftcard": {
                    "configurations": { "stable": true, "labels": ["secondary"], "settings": {} },
                    "integrated_tokens": [
                      {
                        "id": "gc-1", "value": "gc-value-1",
                        "uniqueness_token": "9250004781234567890", "pin_code": "123",
                        "expiration_date": "2027-01-01T00:00:00Z", "favorite": false,
                        "description": { "display_token": "Illicado •••• 7890" }
                      }
                    ]
                  }
                }
              }
            }
        """.trimIndent()

        val params = SessionCodec.decode(TestSessions.widgetData(paymentSessionJson = session))
        val token = params.paymentSession.protocols[Partner.Illicado]!![Method.GiftCard]!!.integratedTokens.single()

        assertEquals("gc-1", token.id)
        assertEquals("9250004781234567890", token.uniquenessToken)
        assertEquals("123", token.pinCode)
        assertEquals("Illicado •••• 7890", token.displayToken)
    }
}
