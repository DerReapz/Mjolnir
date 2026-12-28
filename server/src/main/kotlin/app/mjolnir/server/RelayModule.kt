package app.mjolnir.server

import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.ErrorResponse
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.MjolnirJson
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.bearer
import io.ktor.server.auth.principal
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import app.mjolnir.protocol.Limits
import app.mjolnir.protocol.MAX_FILE_BYTES_HEADER
import app.mjolnir.protocol.RELAY_VERSION_HEADER
import app.mjolnir.protocol.PROTOCOL_VERSION
import io.ktor.http.content.OutgoingContent
import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import io.ktor.server.plugins.PayloadTooLargeException
import kotlinx.serialization.SerializationException
import kotlin.io.path.createTempDirectory
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

fun interface Clock { fun nowMs(): Long }

object SystemClock : Clock { override fun nowMs(): Long = System.currentTimeMillis() }

data class RelayLimits(
    val registrationsPerHourPerIp: Int = 5,
    /** Sign-in and create-account attempts per IP per 15 minutes. */
    val signInsPer15MinPerIp: Int = 30,
    val claimsPerMinute: Int = 10,
    val sendsPerMinute: Int = 60,
    /** Spaces one account may be in (`MJOLNIR_MAX_SPACES`). */
    val maxSpacesPerAccount: Int = 50,
    /** People per space (`MJOLNIR_MAX_MEMBERS`); a person's devices count once. */
    val maxMembersPerSpace: Int = 50,
    /** Per-room storage cap from `MJOLNIR_GUEST_MAX_MB`; null: the global cap (it can only lower that). */
    val guestMaxBytes: Long? = null,
    val guestJoinsPerMinutePerIp: Int = 10,
    val roomsPerHourPerDevice: Int = 30,
    val chatMessagesPerMinute: Int = 60,
    /** Per-file cap for chat attachments from `MJOLNIR_MAX_CHAT_FILE_MB`; null: the per-file limit `MJOLNIR_MAX_FILE_MB`. May exceed it (videos); the upload ceiling follows, deliveries and guest rooms keep the per-file limit. */
    val maxChatFileBytes: Long? = null,
    /** People per voice room, from `MJOLNIR_MAX_VOICE` (1..16). */
    val maxVoicePerRoom: Int = 8,
    /** Admin PIN resets per admin per hour. */
    val pinResetsPerHourPerAdmin: Int = 10,
    /** Updates of the relay itself its admin may ask for per hour. */
    val relayUpdatesPerHour: Int = 6,
    /** New invite links per person per hour. */
    val invitesPerHourPerPerson: Int = 20,
    /** Attempts to join with an invite per IP per 15 minutes, whatever their outcome. */
    val inviteJoinsPer15MinPerIp: Int = 20,
    /** Friend requests per person per hour, whatever their outcome. */
    val friendRequestsPerHourPerPerson: Int = Limits.FRIEND_REQUESTS_PER_HOUR,
)

data class RelayDeps(
    val store: Store,
    /** Permissions, the role hierarchy and locks: who may see and do what in a space. */
    val access: AccessService = AccessService(store),
    val clock: Clock = SystemClock,
    val limits: RelayLimits = RelayLimits(),
    /** Scope for fire-and-forget work such as push pings and event pushes; cancelled when the application stops. */
    val asyncScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    val hub: SessionHub = SessionHub(asyncScope),
    val files: FileStorage = FileStorage(createTempDirectory("mjolnir-files").toFile()),
    val push: PushSender = NoopPushSender,
    /** Hashes and verifies account PINs. Main passes one built from [loadPepper]; the default has a random pepper for this run only. */
    val pins: PinHasher = PinHasher(ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }),
    /** Interval of the `{"type":"heartbeat"}` text frame sent on every open WebSocket (clients use it to detect dead links). */
    val heartbeatMs: Long = 30_000,
    /** How often expired guest rooms are ended (their guest removed and its sockets closed). */
    val roomSweepMs: Long = 15_000,
    val tickets: DownloadTickets = DownloadTickets(),
    /** The relay's release version, `1.0.N`; read from the generated `version.properties`. */
    val version: String = readRelayVersion(),
    /** How long after a device's last connection closes it is reported offline (a quick reconnect reports nothing). */
    val presenceGraceMs: Long = 30_000,
    val presence: PresenceWatch = PresenceWatch(),
    /** Who is in which voice room (in memory only). */
    val voice: VoiceHub = VoiceHub(),
    /** How long a device whose voice socket dropped stays in its room (a reconnect within it takes the slot back silently). */
    val voiceGraceMs: Long = 10_000,
    /** Ping interval and pong timeout of a voice socket, so a half-open link is noticed well within [voiceGraceMs]. */
    val voicePingMs: Long = 5_000,
    /** Runs the calls' timeouts (ringing for 30 s); tests pass one they drive. */
    val callTimer: CallTimer = CoroutineCallTimer(asyncScope),
    /** The calls of DMs and group DMs going on now (in memory only). */
    val calls: CallService = CallService(),
    /** The relay's own updates, asked for by its admin; null when not set up ([relayUpdatesFrom]). */
    val relayUpdates: RelayUpdates? = null,
)

internal fun readRelayVersion(): String {
    val props = java.util.Properties()
    RelayDeps::class.java.getResourceAsStream("/version.properties")?.use { props.load(it) }
    return props.getProperty("version", "1.0.0").trim()
}

/** The registration rate-limit key: Fly's own `Fly-Client-IP` when present, else the last proxy hop. */
internal fun clientIp(call: ApplicationCall): String =
    call.request.header("Fly-Client-IP")?.trim()?.takeIf { it.isNotEmpty() } ?: call.request.origin.remoteHost

/** A WebSocket upgrade on one of the relay's socket routes (`/v1/ws`, `/v1/voice/{roomId}`). */
internal fun isSocketUpgrade(call: ApplicationCall): Boolean =
    isSocketUpgrade(call.request.httpMethod, call.request.path(), call.request.header(HttpHeaders.Upgrade))

internal fun isSocketUpgrade(method: HttpMethod, path: String, upgrade: String?): Boolean =
    method == HttpMethod.Get && (path == "/v1/ws" || path.startsWith("/v1/voice/")) && upgrade.equals("websocket", ignoreCase = true)

/** The phone's background ring listener: the event socket with `?mode=ring` (see [RING_MODE]). */
internal fun isRingListener(call: ApplicationCall): Boolean =
    call.request.path() == "/v1/ws" && call.request.queryParameters["mode"] == RING_MODE

/** [accountId] is null for a guest or a device from before accounts; [guest] is a guest-room browser. */
data class DevicePrincipal(val deviceId: String, val name: String, val kind: DeviceKind, val accountId: String?, val guest: Boolean)

fun DeviceRow.toPrincipal(): DevicePrincipal = DevicePrincipal(id, name, kind, accountId, kind == DeviceKind.GUEST)

/**
 * Who the device acts as in spaces and chats: its account. Every non-guest request past [ProtocolGate] has one; a guest
 * (which reaches no space or chat route) stands for itself.
 */
val DevicePrincipal.personId: String get() = accountId ?: deviceId

/** Queues [event] for every device of each of [personIds] (a guest device id passes through as itself), each device once, but [except]. */
fun RelayDeps.emitToPeople(personIds: Collection<String>, event: RelayEvent, except: String? = null) {
    personIds.toSet().flatMapTo(LinkedHashSet()) { store.deviceIdsOf(it) }.forEach { if (it != except) hub.emit(it, event) }
}

/** Rings the doorbell of every device of each of [personIds] (a guest device id passes through as itself). */
fun RelayDeps.pingPeople(personIds: Collection<String>, kind: PushKind = PushKind.INBOX) {
    personIds.toSet().forEach { pingAccount(it, kind) }
}

val RegisterLimit = RateLimitName("register")
val SignInLimit = RateLimitName("sign-in")
val ClaimLimit = RateLimitName("claim")
val SendLimit = RateLimitName("send")
val ChatMessageLimit = RateLimitName("chat-message")
val PinResetLimit = RateLimitName("pin-reset")
val RelayUpdateLimit = RateLimitName("relay-update")

fun Application.relayModule(deps: RelayDeps) {
    install(ContentNegotiation) { json(MjolnirJson) }
    intercept(ApplicationCallPipeline.Plugins) {
        call.response.headers.append(RELAY_VERSION_HEADER, deps.version)
        call.response.headers.append(MAX_FILE_BYTES_HEADER, deps.files.maxFileBytes.toString())
    }
    install(GuestGuard) { this.deps = deps }
    // Only the last X-Forwarded-For hop is added by our own proxy; earlier entries are whatever the client sent.
    install(XForwardedHeaders) { useLastProxy() }
    install(RequestBodyLimit) {
        // JSON bodies are capped at 1 MiB. Upload chunks are exempt: the PUT handler itself reads at most the
        // Content-Range length (≤ UPLOAD_CHUNK_BYTES, else 400) and rejects any extra byte.
        // A WebSocket's frames arrive on the upgraded request's body, so the socket routes are exempt too (frames are
        // capped by maxFrameSize). Only those GET routes: an Upgrade header on any other request changes nothing.
        bodyLimit { call ->
            if (isChunkUpload(call.request.httpMethod.value, call.request.path())) Long.MAX_VALUE
            else if (isSocketUpgrade(call)) Long.MAX_VALUE
            else Limits.MAX_BODY_BYTES
        }
    }
    install(WebSockets) {
        pingPeriod = 30.seconds
        maxFrameSize = 64L * 1024 // clients send only small frames (voice audio is under 1.3 KB)
    }
    install(StatusPages) {
        exception<PayloadTooLargeException> { call, _ ->
            call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("too_large"))
        }
        exception<BadRequestException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse("bad_request"))
        }
        exception<SerializationException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse("bad_request"))
        }
        exception<IllegalArgumentException> { call, e ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(e.message ?: "bad_request"))
        }
        // The rate limiter answers a bare 429; give it a body. A 429 that has one (`locked`, `too_many_tickets`) is kept.
        status(HttpStatusCode.TooManyRequests) { _: HttpStatusCode ->
            if (content is OutgoingContent.NoContent) call.respond(HttpStatusCode.TooManyRequests, ErrorResponse("rate_limited"))
        }
    }
    install(Authentication) {
        bearer("device") {
            authenticate { cred ->
                deps.store.deviceByTokenHash(sha256Hex(cred.token))
                    ?.takeIf { deps.deviceActive(it) } // a guest token dies with its room
                    // The phone's background ring listener is not the person being around: it leaves last seen alone.
                    ?.also { if (!isRingListener(this)) deps.store.touchLastSeen(it.id, deps.clock.nowMs()) }
                    ?.toPrincipal()
            }
        }
    }
    install(RateLimit) {
        register(RegisterLimit) {
            rateLimiter(limit = deps.limits.registrationsPerHourPerIp, refillPeriod = 1.hours)
            requestKey { call -> clientIp(call) }
        }
        register(SignInLimit) {
            rateLimiter(limit = deps.limits.signInsPer15MinPerIp, refillPeriod = 15.minutes)
            requestKey { call -> clientIp(call) }
        }
        register(ClaimLimit) {
            rateLimiter(limit = deps.limits.claimsPerMinute, refillPeriod = 1.minutes)
            requestKey { call -> call.principal<DevicePrincipal>()?.deviceId ?: call.request.origin.remoteHost }
        }
        register(GuestJoinLimit) {
            rateLimiter(limit = deps.limits.guestJoinsPerMinutePerIp, refillPeriod = 1.minutes)
            requestKey { call -> clientIp(call) }
        }
        register(RoomLimit) {
            rateLimiter(limit = deps.limits.roomsPerHourPerDevice, refillPeriod = 1.hours)
            requestKey { call -> call.principal<DevicePrincipal>()?.deviceId ?: call.request.origin.remoteHost }
        }
        register(ChatMessageLimit) {
            rateLimiter(limit = deps.limits.chatMessagesPerMinute, refillPeriod = 1.minutes)
            requestKey { call -> call.principal<DevicePrincipal>()?.deviceId ?: call.request.origin.remoteHost }
        }
        register(PinResetLimit) {
            rateLimiter(limit = deps.limits.pinResetsPerHourPerAdmin, refillPeriod = 1.hours)
            requestKey { call -> call.principal<DevicePrincipal>()?.personId ?: call.request.origin.remoteHost }
        }
        register(RelayUpdateLimit) {
            rateLimiter(limit = deps.limits.relayUpdatesPerHour, refillPeriod = 1.hours)
            requestKey { call -> call.principal<DevicePrincipal>()?.personId ?: call.request.origin.remoteHost }
        }
        register(InviteCreateLimit) {
            rateLimiter(limit = deps.limits.invitesPerHourPerPerson, refillPeriod = 1.hours)
            requestKey { call -> call.principal<DevicePrincipal>()?.personId ?: call.request.origin.remoteHost }
        }
        register(InviteJoinLimit) {
            rateLimiter(limit = deps.limits.inviteJoinsPer15MinPerIp, refillPeriod = 15.minutes)
            requestKey { call -> clientIp(call) }
        }
        register(FriendRequestLimit) {
            rateLimiter(limit = deps.limits.friendRequestsPerHourPerPerson, refillPeriod = 1.hours)
            requestKey { call -> call.principal<DevicePrincipal>()?.personId ?: call.request.origin.remoteHost }
        }
        register(SendLimit) {
            rateLimiter(limit = deps.limits.sendsPerMinute, refillPeriod = 1.minutes)
            requestKey { call -> call.principal<DevicePrincipal>()?.deviceId ?: call.request.origin.remoteHost }
        }
    }
    // Spaces from before open channels get their `general` once.
    deps.store.ensureDefaultChannels(deps.clock.nowMs())
    // ...and their `Lounge` voice room.
    deps.store.ensureDefaultVoiceRooms(deps.clock.nowMs())
    val purgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    purgeScope.launch {
        while (true) {
            delay(10.minutes)
            try {
                purge(deps)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("purge failed", e)
            }
        }
    }
    purgeScope.launch {
        while (true) {
            delay(deps.roomSweepMs)
            try {
                endExpiredRooms(deps)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("room sweep failed", e)
            }
        }
    }
    monitor.subscribe(ApplicationStopping) { purgeScope.cancel(); deps.asyncScope.cancel() }
    routing {
        install(ProtocolGate) { this.deps = deps }
        get("/health") { call.respondText("ok") }
        get("/version") {
            call.respondText("""{"version":"${deps.version}","protocol":$PROTOCOL_VERSION}""", ContentType.Application.Json)
        }
        accountRoutes(deps)
        relayUpdateRoutes(deps)
        deviceRoutes(deps)
        pairingRoutes(deps)
        spaceRoutes(deps)
        serverRoutes(deps)
        inviteRoutes(deps)
        voiceRoutes(deps)
        chatRoutes(deps)
        friendRoutes(deps)
        dmRoutes(deps)
        sendRoutes(deps)
        fileRoutes(deps)
        roomRoutes(deps)
        guestPageRoutes()
    }
}
