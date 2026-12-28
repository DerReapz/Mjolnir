package app.mjolnir.server

import app.mjolnir.protocol.ClaimRequest
import app.mjolnir.protocol.ClaimResponse
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.PushTokenRequest
import app.mjolnir.protocol.PairingCodeResponse
import app.mjolnir.protocol.PairingStatus
import app.mjolnir.protocol.RelayEvent
import app.mjolnir.protocol.MjolnirJson
import app.mjolnir.protocol.RegisterRequest
import app.mjolnir.protocol.RegisterResponse
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.delete
import io.ktor.server.application.Application
import app.mjolnir.protocol.GuestJoinRequest
import app.mjolnir.protocol.GuestJoinResponse
import app.mjolnir.protocol.RoomResponse
import app.mjolnir.protocol.Delivery
import app.mjolnir.protocol.SendRequest
import app.mjolnir.protocol.SendResponse
import app.mjolnir.protocol.Tab
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import app.mjolnir.protocol.CreateUploadRequest
import app.mjolnir.protocol.FileRef
import app.mjolnir.protocol.UploadStatus
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import app.mjolnir.protocol.CreateAccountRequest
import app.mjolnir.protocol.PROTOCOL_HEADER
import app.mjolnir.protocol.PROTOCOL_VERSION
import app.mjolnir.protocol.SessionResponse
import app.mjolnir.protocol.SignInRequest
import io.ktor.client.plugins.defaultRequest
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory

fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

class FakeClock(var now: Long = 1_700_000_000_000L) : Clock {
    override fun nowMs(): Long = now
}

/** Reads a device's events; presence events are skipped unless [presence] (they arrive whenever a co-member connects). */
class EventReader(private val incoming: kotlinx.coroutines.channels.ReceiveChannel<Frame>, private val presence: Boolean = false) {
    suspend fun next(): RelayEvent = withTimeout(5_000) { receive() }

    /** The next event within [ms], or null when none comes. */
    suspend fun nextOrNull(ms: Long): RelayEvent? = withTimeoutOrNull(ms) { receive() }

    private suspend fun receive(): RelayEvent {
        while (true) {
            val frame = incoming.receive() as Frame.Text
            val event = MjolnirJson.decodeFromString(RelayEvent.serializer(), frame.readText())
            if (presence || event !is RelayEvent.PresenceChanged) return event
        }
    }
}

/** The PIN of every account [RelayTestScope.register] creates. */
const val TEST_PIN = "135790"

class RelayTestScope(
    /** Sends `Mjolnir-Protocol: 2` on every request, as the apps do. */
    val client: HttpClient,
    val deps: RelayDeps,
    val clock: FakeClock,
    val application: Application,
    /** Sends no protocol header (an old app, or the guest browser page). */
    val rawClient: HttpClient,
) {
    val store: Store get() = deps.store
    private var accounts = 0

    suspend fun createAccountResponse(
        username: String, pin: String = TEST_PIN, displayName: String? = null,
        deviceName: String = "Pixel 8", kind: DeviceKind = DeviceKind.PHONE, bearer: String? = null,
    ): HttpResponse =
        client.post("/v1/accounts") {
            bearer?.let { bearerAuth(it) }
            contentType(ContentType.Application.Json)
            setBody(CreateAccountRequest(username, displayName, pin, deviceName, kind))
        }

    suspend fun createAccount(
        username: String, pin: String = TEST_PIN, displayName: String? = null,
        deviceName: String = "Pixel 8", kind: DeviceKind = DeviceKind.PHONE,
    ): SessionResponse {
        val r = createAccountResponse(username, pin, displayName, deviceName, kind)
        check(r.status == HttpStatusCode.Created) { "create account failed: ${r.status} ${r.bodyAsText()}" }
        return r.body()
    }

    suspend fun signInResponse(
        username: String, pin: String = TEST_PIN, deviceName: String = "PC", kind: DeviceKind = DeviceKind.PC,
        bearer: String? = null, ip: String? = null,
    ): HttpResponse =
        client.post("/v1/accounts/sign-in") {
            bearer?.let { bearerAuth(it) }
            ip?.let { header("Fly-Client-IP", it) }
            contentType(ContentType.Application.Json)
            setBody(SignInRequest(username, pin, deviceName, kind))
        }

    /**
     * A new device on a new account: username `u<n>` (zero-padded to the 3-character minimum: `u001`), PIN [TEST_PIN], display name and device name [name]. The account
     * id differs from the device id.
     */
    suspend fun register(name: String = "Pixel 8", kind: DeviceKind = DeviceKind.PHONE): RegisterResponse {
        val s = createAccount("u%03d".format(++accounts), displayName = name, deviceName = name, kind = kind)
        return RegisterResponse(s.deviceId, s.token!!)
    }

    /** The account id of [device]. */
    fun accountOf(device: RegisterResponse): String = store.device(device.deviceId)!!.accountId!!

    /** The username of [device]'s account. */
    fun usernameOf(device: RegisterResponse): String = store.account(accountOf(device))!!.username

    /** A new device signed in to [of]'s account: a second device of the same person. */
    suspend fun secondDevice(of: RegisterResponse, name: String = "PC", kind: DeviceKind = DeviceKind.PC): RegisterResponse {
        val r = signInResponse(usernameOf(of), deviceName = name, kind = kind)
        check(r.status == HttpStatusCode.OK) { "sign-in failed: ${r.status} ${r.bodyAsText()}" }
        val s = r.body<SessionResponse>()
        return RegisterResponse(s.deviceId, s.token!!)
    }

    suspend fun status(device: RegisterResponse, pairingId: String): PairingStatus =
        client.get("/v1/pairings/$pairingId") { bearerAuth(device.token) }.body()

    suspend fun peers(device: RegisterResponse): List<Peer> =
        client.get("/v1/peers") { bearerAuth(device.token) }.body()

    /** A PC and a phone of one person (since pairing went, the way two devices may send to each other). */
    suspend fun pairedPcAndPhone(): Pair<RegisterResponse, RegisterResponse> {
        val pc = register("PC", DeviceKind.PC)
        val phone = secondDevice(pc, "Pixel 8", DeviceKind.PHONE)
        return pc to phone
    }

    suspend fun sendStatus(from: RegisterResponse, to: String, tabs: List<Tab>): HttpStatusCode =
        client.post("/v1/send") { bearerAuth(from.token); contentType(ContentType.Application.Json); setBody(SendRequest(to, tabs)) }.status

    suspend fun send(from: RegisterResponse, to: String, tabs: List<Tab>): SendResponse {
        val r = client.post("/v1/send") { bearerAuth(from.token); contentType(ContentType.Application.Json); setBody(SendRequest(to, tabs)) }
        check(r.status == HttpStatusCode.Accepted) { "send failed: ${r.status}" }
        return r.body()
    }

    suspend fun inbox(device: RegisterResponse): List<Delivery> =
        client.get("/v1/inbox") { bearerAuth(device.token) }.body()

    suspend fun createUploadResponse(device: RegisterResponse, relativePath: String, mime: String, size: Long): HttpResponse =
        client.post("/v1/uploads") {
            bearerAuth(device.token); contentType(ContentType.Application.Json)
            setBody(CreateUploadRequest(relativePath, mime, size))
        }

    suspend fun createUpload(device: RegisterResponse, relativePath: String, mime: String, size: Long): UploadStatus {
        val r = createUploadResponse(device, relativePath, mime, size)
        check(r.status == HttpStatusCode.Created) { "create upload failed: ${r.status}" }
        return r.body()
    }

    /** PUTs bytes[from, to) with `Content-Range: bytes from-(to-1)/total`. */
    suspend fun putChunkResponse(
        device: RegisterResponse, uploadId: String, bytes: ByteArray, from: Int, to: Int, total: Long = bytes.size.toLong(),
    ): HttpResponse =
        client.put("/v1/uploads/$uploadId") {
            bearerAuth(device.token)
            header(HttpHeaders.ContentRange, "bytes $from-${to - 1}/$total")
            contentType(ContentType.Application.OctetStream)
            setBody(bytes.copyOfRange(from, to))
        }

    suspend fun putChunk(device: RegisterResponse, uploadId: String, bytes: ByteArray, from: Int, to: Int): UploadStatus {
        val r = putChunkResponse(device, uploadId, bytes, from, to)
        check(r.status == HttpStatusCode.OK) { "put chunk failed: ${r.status}" }
        return r.body()
    }

    suspend fun upload(
        device: RegisterResponse, relativePath: String, bytes: ByteArray, mime: String = "application/octet-stream",
    ): FileRef {
        val s = createUpload(device, relativePath, mime, bytes.size.toLong())
        if (bytes.isEmpty()) return s.file!!
        return putChunk(device, s.uploadId, bytes, 0, bytes.size).file!!
    }

    suspend fun sendFiles(from: RegisterResponse, to: String, fileIds: List<String>): HttpResponse =
        client.post("/v1/send") {
            bearerAuth(from.token); contentType(ContentType.Application.Json)
            setBody(SendRequest(to, fileIds = fileIds))
        }

    suspend fun setPushToken(device: RegisterResponse, token: String): HttpStatusCode =
        client.put("/v1/devices/me/push-token") {
            bearerAuth(device.token); contentType(ContentType.Application.Json); setBody(PushTokenRequest(token))
        }.status

    suspend fun openRoomResponse(owner: RegisterResponse): HttpResponse =
        client.post("/v1/rooms") { bearerAuth(owner.token) }

    suspend fun openRoom(owner: RegisterResponse): RoomResponse {
        val r = openRoomResponse(owner)
        check(r.status == HttpStatusCode.Created) { "open room failed: ${r.status}" }
        return r.body()
    }

    suspend fun joinResponse(secret: String): HttpResponse =
        client.post("/v1/guest/join") { contentType(ContentType.Application.Json); setBody(GuestJoinRequest(secret)) }

    suspend fun join(secret: String): GuestJoinResponse {
        val r = joinResponse(secret)
        check(r.status == HttpStatusCode.Created) { "join failed: ${r.status}" }
        return r.body()
    }

    /** Opens a room for [owner] and joins it; returns the room and the guest as a device. */
    suspend fun guestOf(owner: RegisterResponse): Pair<RoomResponse, RegisterResponse> {
        val room = openRoom(owner)
        return room to join(room.secret).asDevice()
    }

    suspend fun endRoom(owner: RegisterResponse, roomId: String): HttpStatusCode =
        client.delete("/v1/rooms/$roomId") { bearerAuth(owner.token) }.status

    suspend fun <T> withEvents(device: RegisterResponse, presence: Boolean = false, block: suspend EventReader.() -> T): T =
        run {
            var result: Result<T>? = null
            client.webSocket("/v1/ws", request = { bearerAuth(device.token) }) {
                withTimeout(5_000) { while (!deps.hub.isConnected(device.deviceId)) delay(10) }
                result = runCatching { EventReader(incoming, presence).block() }
            }
            result!!.getOrThrow()
        }
}

fun GuestJoinResponse.asDevice() = RegisterResponse(deviceId, token)

fun relayTest(
    clock: FakeClock = FakeClock(),
    limits: RelayLimits = RelayLimits(),
    files: FileStorage = FileStorage(createTempDirectory("mjolnir-files").toFile()),
    push: PushSender = NoopPushSender,
    heartbeatMs: Long = 30_000,
    roomSweepMs: Long = 15_000,
    version: String = "1.0.0",
    presenceGraceMs: Long = 30_000,
    voiceGraceMs: Long = 10_000,
    voicePingMs: Long = 5_000,
    store: Store = Store("jdbc:sqlite::memory:"),
    pins: PinHasher = PinHasher(ByteArray(32) { it.toByte() }),
    /** Drives the calls' ringing timers; null: the real one (30 s on the clock). */
    callTimer: CallTimer? = null,
    /** The relay's own updates; null: not set up. */
    relayUpdates: RelayUpdates? = null,
    block: suspend RelayTestScope.() -> Unit,
) = testApplication {
    val deps = RelayDeps(
        store = store, clock = clock, limits = limits, files = files, push = push, pins = pins,
        heartbeatMs = heartbeatMs, roomSweepMs = roomSweepMs, version = version, presenceGraceMs = presenceGraceMs,
        voiceGraceMs = voiceGraceMs, voicePingMs = voicePingMs, relayUpdates = relayUpdates,
    ).let { d -> if (callTimer != null) d.copy(callTimer = callTimer) else d }
    var app: Application? = null
    application { relayModule(deps); app = this }
    startApplication()
    val client = createClient {
        install(ContentNegotiation) { json(MjolnirJson) }
        install(WebSockets)
        defaultRequest { header(PROTOCOL_HEADER, PROTOCOL_VERSION.toString()) }
    }
    val rawClient = createClient {
        install(ContentNegotiation) { json(MjolnirJson) }
        install(WebSockets)
    }
    RelayTestScope(client, deps, clock, app!!, rawClient).block()
}
