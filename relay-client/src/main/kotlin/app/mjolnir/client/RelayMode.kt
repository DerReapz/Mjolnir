package app.mjolnir.client

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import app.mjolnir.protocol.MjolnirJson
import app.mjolnir.protocol.PROTOCOL_VERSION

/**
 * DEVICE: a relay from before accounts; the app works as it always has (registration, pairing, no account screens).
 * ACCOUNTS: a relay with username + PIN accounts (protocol 2 or later); the app needs a signed-in account.
 */
enum class RelayMode { DEVICE, ACCOUNTS }

/**
 * Asks the relay at [baseUrl] which mode it is in, from `GET /version`'s `protocol`: [PROTOCOL_VERSION] or later is
 * ACCOUNTS; a missing or unparsable `protocol` (or no `/version` at all) is DEVICE. A relay that can't be reached, or
 * answers with a server error, says nothing about its mode: [last] is kept.
 */
suspend fun probeRelayMode(http: HttpClient, baseUrl: String, last: RelayMode = RelayMode.DEVICE): RelayMode {
    val response = try {
        http.get("${baseUrl.trimEnd('/')}/version")
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return last
    }
    if (response.status.value >= 500) return last
    if (response.status.value !in 200..299) return RelayMode.DEVICE
    val protocol = try {
        (MjolnirJson.parseToJsonElement(response.bodyAsText()) as? JsonObject)?.get("protocol")?.jsonPrimitive?.intOrNull
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    return if (protocol != null && protocol >= PROTOCOL_VERSION) RelayMode.ACCOUNTS else RelayMode.DEVICE
}
