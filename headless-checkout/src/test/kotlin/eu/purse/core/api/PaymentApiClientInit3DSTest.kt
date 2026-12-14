package eu.purse.core.api

import eu.purse.checkout.FakePaymentApi
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/** `POST /3ds/init` — web's `init3DS`, the PSP's device-data collection before a vault card's `/validate`. */
class PaymentApiClientInit3DSTest {

    private fun client(api: FakePaymentApi) = PaymentApiClient("key", api.apiRoot, "entity-1", "session-1")

    @Test
    fun `posts the item to the session's 3ds init and reads the step and the collection request`() {
        FakePaymentApi().use { api ->
            api.respond(
                "3ds/init",
                """
                {"step_id": 1, "status": {"action": "INIT_THREE_DS", "state": "SUCCESS"},
                 "plugin_result": {"logs": {"redirection_url": "https://acs.example/3ds-method",
                                            "redirection_json": "{\"threeDSMethodData\":\"abc\"}"}}}
                """.trimIndent(),
            )
            val item = JSONObject().put("partner", "payline").put("payment_data", JSONObject().put("vault_vendor_token_id", "vt"))

            val result = client(api).init3DS(item)

            val request = api.requests.single()
            assertEquals("POST", request.method)
            assertEquals("/payment/v1/entity-1/sessions/session-1/3ds/init", request.path)
            assertEquals("vt", request.json.getJSONObject("payment_data").getString("vault_vendor_token_id"))
            assertEquals(1, result.stepId)
            assertEquals("https://acs.example/3ds-method", result.logs?.getString("redirection_url"))
        }
    }

    @Test
    fun `an answer without logs means no collection`() {
        FakePaymentApi().use { api ->
            api.respond("3ds/init", """{"step_id": 1, "plugin_result": {"status": "SUCCESS"}}""")

            assertNull(client(api).init3DS(JSONObject()).logs)
        }
    }

    @Test
    fun `a refused 3ds init fails the call with the API error code`() {
        FakePaymentApi().use { api ->
            api.on("3ds/init") { 409 to """{"error":"CONFLICT"}""" }

            val thrown = assertThrows(PaymentApiException::class.java) { client(api).init3DS(JSONObject()) }

            assertEquals(409, thrown.status)
            assertEquals("CONFLICT", thrown.errorCode)
        }
    }
}
