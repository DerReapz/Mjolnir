package app.mjolnir.client

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.Serializable
import app.mjolnir.protocol.MjolnirJson

/**
 * DEVICE: a relay from before accounts; the app works as it always has (registration, pairing, no account screens).
 * ACCOUNTS: a relay with username + PIN accounts (protocol 2 or later); the app needs a signed-in account.
 */
@Serializable enum class RelayMode { DEVICE, ACCOUNTS }

/** The first `/version` protocol with accounts; every later one has them too. */
const val MIN_ACCOUNTS_PROTOCOL = 2

/**
 * Asks the relay at [baseUrl] which mode it is in, from `GET /version`. Only a relay's own answer decides: a JSON
 * object with its `version` and a `protocol` of [MIN_ACCOUNTS_PROTOCOL] or more is ACCOUNTS; one with no `protocol`
 * (a relay from before accounts) or a lower one is DEVICE. Anything else keeps [last]: no connection, any non-2xx
 * status (a proxy's 404 or 407 while the relay restarts, a 5xx), or a 2xx that isn't the relay's version (a captive
 * portal's page, an unparsable `protocol`).
 */
suspend fun probeRelayMode(http: HttpClient, baseUrl: String, last: RelayMode = RelayMode.DEVICE): RelayMode {
    val response = try {
        http.get("${baseUrl.trimEnd('/')}/version")
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return last
    }
    if (response.status.value !in 200..299) return last
    val version = try {
        MjolnirJson.parseToJsonElement(response.bodyAsText()) as? JsonObject
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    if (version == null || version["version"] !is JsonPrimitive) return last
    val protocol = version["protocol"] ?: return RelayMode.DEVICE
    val n = (protocol as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return last
    return if (n >= MIN_ACCOUNTS_PROTOCOL) RelayMode.ACCOUNTS else RelayMode.DEVICE
}
