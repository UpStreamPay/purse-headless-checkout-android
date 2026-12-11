package eu.purse.core.payload

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ValidationResultTest {

    private val result = ValidationResult.fromJson(
        JSONObject(
            """
            {"global_status": "SUCCESS", "results": [
              {"partner": "giftcard-partner", "method": "giftcard", "plugin_result": {"logs": {"masked_card": "1234"}}},
              {"partner": "payzen", "method": "creditcard",
               "plugin_result": {"logs": {"publicKey": "pk", "authenticationUrl": "https://api.payzen.eu/auth"}}}
            ]}
            """.trimIndent(),
        ),
    )

    @Test
    fun `pluginLogs reads the logs of the item matching partner and method`() {
        assertEquals("https://api.payzen.eu/auth", result.pluginLogs("payzen", "creditcard")?.getString("authenticationUrl"))
    }

    @Test
    fun `pluginLogs is null for an item the answer does not carry`() {
        assertNull(result.pluginLogs("payline", "creditcard"))
        assertNull(ValidationResult.fromJson(JSONObject("""{"global_status":"SUCCESS"}""")).pluginLogs("payzen", "creditcard"))
    }
}
