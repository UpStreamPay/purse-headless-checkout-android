// Web: packages/sdk/src/API/payment-api.ts
// Same: `{root}/{entityId}/sessions/{sessionId}/init|validate`, /simulation endpoints.
// Differs: a deprecated GET session (web has none; it answers 401 to the client key).
// Differs: blocking HttpURLConnection; callers hop to Dispatchers.IO.
package eu.purse.core.api

import eu.purse.checkout.confirmation.SESSION_READ_DEPRECATED
import eu.purse.core.payload.Init3DSResult
import eu.purse.core.payload.ValidateItemPayload
import eu.purse.core.payload.ValidationResult
import eu.purse.core.payment.LoanProduct
import eu.purse.core.payment.LoanSimulation
import eu.purse.core.payment.Method
import eu.purse.core.payment.Partner
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Thin, synchronous Payment API client. Mirrors web's `FetchPaymentAPI`
 * (usp-widget `packages/sdk/.../payment-api.ts`): posts JSON to
 * `{apiRoot}/{entityId}/sessions/{sessionId}/<path>` with `x-api-key` auth.
 *
 * Blocking on purpose — this module pulls in no OkHttp, so callers must invoke it off the main
 * thread (`:headless-checkout` does so behind its coroutine-backed surface).
 *
 * @param apiRoot the Payment API root, e.g. `https://api.purse-test.com/payment/v1` (see
 * [eu.purse.core.environment.PurseEnvironment.paymentApiRoot]). A trailing slash is tolerated.
 */
class PaymentApiClient(
    /** The session's gateway `api_key` — sent as `x-api-key`, and lent to Secure Fields' 3DS calls. */
    internal val apiKey: String,
    apiRoot: String,
    private val entityId: String,
    private val sessionId: String,
) {
    private val root: String = apiRoot.trimEnd('/')

    /**
     * `POST /3ds/init` — web's `FetchPaymentAPI.init3DS`: the PSP's 3-D Secure device-data collection
     * for a vault card, sent with the `/validate` item (vault token included) before `/validate`.
     * Not guarded or retried: like web, a failure ends the attempt before `/validate` is sent, so
     * nothing was charged and the shopper may submit again.
     */
    internal fun init3DS(payload: JSONObject): Init3DSResult = Init3DSResult.fromJson(post("/3ds/init", payload.toString()))

    /**
     * `POST /init` — see docs/architecture/headless-checkout.md#init-and-validate. Runs under
     * [InitGuard]: concurrent duplicates coalesce, a transient failure (no status, a non-JSON
     * answer, ≥ 500) is sent up to 3 times in all, and a call that failed for good fast-rejects
     * every repeat of the same call.
     */
    fun init(payload: JSONObject): JSONObject =
        InitGuard.run(InitGuard.keyFor(sessionId, payload)) { post("/init", payload.toString()) }

    /**
     * `POST /validate` — the validate call takes a JSON *array* of items (one per method being
     * submitted), mirroring web's `FetchPaymentAPI.validate`. Returns the `{results, redirection,
     * global_status}` object. See docs/architecture/headless-checkout.md#init-and-validate.
     *
     * Sent at most once per session, process-wide ([ValidateGuard]): never retried, never replayed
     * by the HTTP stack, and refused (`errorCode == VALIDATE_ALREADY_SENT`, nothing sent) while
     * another `/validate` for the session is in flight or after one the server may have accepted.
     */
    fun validate(payload: JSONArray): JSONObject =
        ValidateGuard.run(sessionId) { post("/validate", payload.toString()) }

    /**
     * Typed `POST /validate` — serializes each [ValidateItemPayload] and parses the response into a
     * [ValidationResult]. This is what `:headless-checkout`'s "create payment" pipeline calls.
     */
    fun validate(items: List<ValidateItemPayload>): ValidationResult {
        val array = JSONArray()
        items.forEach { array.put(it.toJson()) }
        return ValidationResult.fromJson(validate(array))
    }

    /**
     * `GET /{entityId}/sessions/{sessionId}` — every transaction (`/init`/`/validate` call) made
     * so far against this session, each with its own `status`.
     *
     * **Deprecated**: the Payment API answers `401` to the client key this client sends, so only the
     * merchant's backend, with its own credentials, can read it. Removed in the next major.
     */
    @Deprecated(SESSION_READ_DEPRECATED)
    fun getSession(): JSONArray {
        val responseBody = execute("GET", path = "", body = null)
        return try {
            JSONArray(responseBody)
        } catch (_: JSONException) {
            // Neither the JSONException's message nor the exception itself: org.json quotes the body.
            throw PaymentApiException("Payment API GET session returned non-JSON", path = "")
        }
    }

    /**
     * `POST {root}/simulation/{entityId}/{partner}/{method}` — one BNPL instalment schedule for
     * [product], web's `FetchPaymentAPI.getSimulation`. Not session-scoped: the merchant entity
     * is enough, so the URL skips `/sessions/{sessionId}`.
     *
     * @throws PaymentApiException with `errorCode == INVALID_LOAN_SIMULATION` when the response
     * has no `plugin_result` (web's `INVALID_LOAN_SIMULATION`); `:headless-checkout` maps it to
     * `PurseErrorCode.INVALID_LOAN_SIMULATION`. Transport/HTTP failures as for every other call.
     */
    fun getSimulation(partner: Partner, method: Method, product: LoanProduct): LoanSimulation {
        val path = simulationPath(partner, method)
        val response = post(path, product.toJson().toString(), url = "$root$path")
        return LoanSimulation.fromResponse(response) ?: throw PaymentApiException(
            "Payment API $path returned no usable simulation data",
            errorCode = INVALID_LOAN_SIMULATION,
            path = path,
        )
    }

    /**
     * `POST {root}/simulation/{entityId}/{partner}/{method}/multi` — every schedule the partner
     * offers for [product], web's `getSimulationMulti`. Candidates without a `plugin_result` are
     * skipped rather than failing the call, matching web.
     */
    fun getSimulationMulti(partner: Partner, method: Method, product: LoanProduct): List<LoanSimulation> {
        val path = simulationPath(partner, method) + "/multi"
        val responseBody = execute("POST", path, product.toJson().toString(), url = "$root$path")
        val candidates = try {
            JSONArray(responseBody)
        } catch (_: JSONException) {
            throw PaymentApiException("Payment API $path returned non-JSON array", path = path)
        }
        return (0 until candidates.length()).mapNotNull { index ->
            candidates.optJSONObject(index)?.let(LoanSimulation::fromResponse)
        }
    }

    private fun simulationPath(partner: Partner, method: Method): String =
        "/simulation/$entityId/${partner.wireValue}/${method.wireValue}"

    /**
     * The `error` code from an API JSON error body, or `null` when the body isn't that shape —
     * web's `#init` parses the same field to classify `SESSION_ALREADY_SUBMITTED_ERROR` /
     * `SESSION_EXPIRED` / `NOT_FOUND`.
     */
    private fun parseErrorCode(responseBody: String): String? = try {
        JSONObject(responseBody).optString("error").ifBlank { null }
    } catch (_: JSONException) {
        null
    }

    private fun post(path: String, body: String, url: String = sessionUrl(path)): JSONObject {
        val responseBody = execute("POST", path, body, url)
        return try {
            JSONObject(responseBody)
        } catch (_: JSONException) {
            throw PaymentApiException("Payment API $path returned non-JSON", path = path)
        }
    }

    /** Session-scoped URL — every call but the simulation ones lives under the session. */
    private fun sessionUrl(path: String): String = "$root/$entityId/sessions/$sessionId$path"

    private fun execute(method: String, path: String, body: String?, url: String = sessionUrl(path)): String =
        eu.purse.core.monitoring.ApiCallMonitor.time(method, path) { executeUnmonitored(method, path, body, url) }

    private fun executeUnmonitored(method: String, path: String, body: String?, url: String): String {
        val bytes = body?.toByteArray()
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("x-api-key", apiKey)
            if (bytes != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                // Streamed, not buffered: `HttpURLConnection` silently re-sends a buffered body once
                // when the answer is lost after the request went out (Android's OkHttp-based
                // implementation and the JDK's alike). For `/validate` that replay reaches the server
                // as a second submit, answered `400 SESSION_ALREADY_SUBMITTED_ERROR` and hiding the
                // first, accepted one (SDK-12621). A streamed body cannot be replayed: the failure
                // surfaces as an outcome-unknown error instead.
                setFixedLengthStreamingMode(bytes.size)
            }
        }
        // Until the body is handed to the socket, the server cannot have seen the request.
        var requestSent = bytes == null
        return try {
            bytes?.let { payload ->
                connection.outputStream.use { it.write(payload) }
                requestSent = true
            }
            // Web's FetchPaymentAPI treats status < 400 as success.
            val code = connection.responseCode
            val stream = if (code < 400) connection.inputStream else connection.errorStream
            val responseBody = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code >= 400) {
                // The body stays out of the message: it is partner/backend wording that ends up in
                // telemetry and merchant logs. The parsed `error` code is what a caller acts on.
                val errorCode = parseErrorCode(responseBody)
                throw PaymentApiException(
                    "Payment API $method $path failed: HTTP $code" + (errorCode?.let { " ($it)" } ?: ""),
                    status = code,
                    errorCode = errorCode,
                    path = path,
                )
            }
            responseBody
        } catch (e: IOException) {
            throw PaymentApiException(
                "Payment API $method $path failed: ${e.message}",
                e,
                path = path,
                requestSent = requestSent,
            )
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        /** [PaymentApiException.errorCode] for a `/simulation` answer without `plugin_result`. */
        const val INVALID_LOAN_SIMULATION = "INVALID_LOAN_SIMULATION"
    }
}
