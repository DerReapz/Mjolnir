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
 * ACCOUNTS: a relay with username + PIN accounts (protocol 2); the app needs a signed-in account.
 * SERVERS: an accounts relay with servers (protocol 3): categories, roles, locks, invite links and Away.
 * FRIENDS: a servers relay with friends (protocol 4 or later): friends, blocks, DMs, group DMs and calls.
 * [serverFeatures] is whether the apps show servers; device mode and a protocol 2 relay hide them. [friendFeatures] is
 * whether they show friends, DMs and calls; every relay below protocol 4 hides them.
 */
@Serializable enum class RelayMode(val serverFeatures: Boolean, val friendFeatures: Boolean = false) {
    DEVICE(false), ACCOUNTS(false), SERVERS(true), FRIENDS(true, true);

    /** Any mode with accounts (ACCOUNTS or SERVERS). */
    val hasAccounts: Boolean get() = this != DEVICE
}

/** The first `/version` protocol with accounts; every later one has them too. */
const val MIN_ACCOUNTS_PROTOCOL = 2

/** The first `/version` protocol with servers (categories, roles, invite links, Away): [RelayMode.SERVERS]. */
const val MIN_SERVERS_PROTOCOL = 3

/** The first `/version` protocol with friends, DMs and calls: [RelayMode.FRIENDS]. */
const val MIN_FRIENDS_PROTOCOL = 4

/**
 * Asks the relay at [baseUrl] which mode it is in, from `GET /version`. Only a relay's own answer decides: a JSON
 * object with its `version` and a `protocol` of [MIN_ACCOUNTS_PROTOCOL] or more is ACCOUNTS; one with no `protocol`
 * (a relay from before accounts) or a lower one is DEVICE; [MIN_SERVERS_PROTOCOL] is SERVERS; [MIN_FRIENDS_PROTOCOL] or more is FRIENDS. Anything else keeps [last]: no connection, any non-2xx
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
    return when {
        n >= MIN_FRIENDS_PROTOCOL -> RelayMode.FRIENDS
        n >= MIN_SERVERS_PROTOCOL -> RelayMode.SERVERS
        n >= MIN_ACCOUNTS_PROTOCOL -> RelayMode.ACCOUNTS
        else -> RelayMode.DEVICE
    }
}
