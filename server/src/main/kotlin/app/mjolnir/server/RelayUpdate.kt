package app.mjolnir.server

import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.MjolnirJson
import app.mjolnir.protocol.RelayUpdateState
import app.mjolnir.protocol.RelayUpdateStatus
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

private val log = LoggerFactory.getLogger("app.mjolnir.server.RelayUpdate")

/** Whatever replaces the relay with a newer version of itself. */
interface RelayUpdater {
    /**
     * Looks for a newer relay and installs it. Returns only when this relay was not replaced:
     * [RelayUpdateState.UP_TO_DATE] or [RelayUpdateState.FAILED].
     */
    suspend fun update(): RelayUpdateState
}

/**
 * Asks Watchtower ([baseUrl], e.g. `http://watchtower:8080`) to update the relay's container, and no other: its name is
 * fixed here, never taken from a request. [token] is Watchtower's API token; it is never logged.
 *
 * The call waits for Watchtower's answer. When there is a newer image Watchtower stops this relay before it answers; it
 * finishes the replacement even though the call ends with the relay.
 */
class WatchtowerUpdater(
    private val baseUrl: String,
    private val token: String,
    /** Just over Watchtower's own limit for an update (10 minutes). */
    private val timeoutMs: Long = 11 * 60_000L,
) : RelayUpdater {
    private val http: HttpClient by lazy {
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build()
    }

    override suspend fun update(): RelayUpdateState = try {
        val request = HttpRequest.newBuilder(URI("${baseUrl.trim().trimEnd('/')}/v1/update?container=$RELAY_CONTAINER"))
            .timeout(Duration.ofMillis(timeoutMs))
            .header("Authorization", "Bearer $token")
            .POST(HttpRequest.BodyPublishers.noBody())
            .build()
        val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        if (response.statusCode() != 200) failed("Watchtower answered ${response.statusCode()}")
        else MjolnirJson.decodeFromString(WatchtowerAnswer.serializer(), response.body()).summary.outcome()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        failed(e.javaClass.simpleName) // its message may quote the address or the answer
    }

    /** Only a clean look at the relay's container that found nothing newer is up to date. */
    private fun WatchtowerSummary.outcome(): RelayUpdateState = when {
        scanned == 0 && skipped == 0 -> failed("Watchtower watches no container named $RELAY_CONTAINER")
        scanned == 0 || scanFailed || updated + failed + skipped + stale > 0 ->
            failed("Watchtower did not replace the relay (updated=$updated failed=$failed skipped=$skipped stale=$stale)")
        else -> RelayUpdateState.UP_TO_DATE
    }

    private fun failed(why: String): RelayUpdateState {
        log.warn("relay update failed: {}", why)
        return RelayUpdateState.FAILED
    }

    companion object {
        const val RELAY_CONTAINER = "mjolnir-relay"
    }
}

@Serializable private data class WatchtowerAnswer(val summary: WatchtowerSummary)
@Serializable private data class WatchtowerSummary(
    val scanned: Int, val updated: Int, val failed: Int, val skipped: Int = 0, val stale: Int = 0,
    @SerialName("scan_failed") val scanFailed: Boolean = false,
)

/** The relay's own updates: who may ask for one ([adminUsername], the relay's admin), and the one running or last run. */
class RelayUpdates(val adminUsername: String, private val updater: RelayUpdater) {
    @Volatile var state: RelayUpdateState = RelayUpdateState.IDLE
        private set

    fun isAdmin(account: AccountRow): Boolean = account.username == Names.key(adminUsername)

    /** Starts an update in [scope], or joins the running one. */
    fun start(scope: CoroutineScope) {
        synchronized(this) {
            if (state == RelayUpdateState.RUNNING) return
            state = RelayUpdateState.RUNNING
        }
        log.info("relay update asked for by the relay admin")
        scope.launch {
            state = try {
                updater.update()
            } catch (e: CancellationException) {
                throw e // the relay is stopping, most likely to be replaced: still running, for whoever asks meanwhile
            } catch (e: Exception) {
                log.warn("relay update failed: {}", e.javaClass.simpleName)
                RelayUpdateState.FAILED
            }
        }
    }
}

/** The relay's updates as set in the environment, or null when any of the three settings is missing (the feature is off). */
internal fun relayUpdatesFrom(env: (String) -> String?): RelayUpdates? {
    val names = listOf("MJOLNIR_ADMIN", "MJOLNIR_UPDATER_URL", "MJOLNIR_UPDATER_TOKEN")
    val (admin, url, token) = names.map { env(it)?.trim()?.ifEmpty { null } }
    if (admin == null || url == null || token == null) {
        val missing = names.filter { env(it).isNullOrBlank() }
        if (missing.size < names.size) log.warn("Updating the relay from the app is off: {} not set", missing.joinToString())
        return null
    }
    return RelayUpdates(admin, WatchtowerUpdater(url, token))
}

/** `/v1/relay/update`, for the relay's admin only: to anyone else, and on a relay without it, it does not exist (404). */
fun Route.relayUpdateRoutes(deps: RelayDeps) {
    suspend fun ApplicationCall.updatesForAdmin(): RelayUpdates? {
        val account = principal<DevicePrincipal>()!!.accountId?.let { deps.store.account(it) }
        val updates = deps.relayUpdates?.takeIf { account != null && it.isAdmin(account) }
        if (updates == null) respond(HttpStatusCode.NotFound, ErrorResponse("not_found"))
        return updates
    }

    authenticate("device") {
        rateLimit(RelayUpdateLimit) {
            post("/v1/relay/update") {
                val updates = call.updatesForAdmin() ?: return@post
                updates.start(deps.asyncScope)
                call.respond(HttpStatusCode.Accepted, RelayUpdateStatus(RelayUpdateState.RUNNING, deps.version))
            }
        }
        get("/v1/relay/update") {
            val updates = call.updatesForAdmin() ?: return@get
            call.respond(RelayUpdateStatus(updates.state, deps.version))
        }
    }
}
