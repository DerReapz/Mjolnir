package app.mjolnir.desktop

import app.mjolnir.client.InboxDrainer
import app.mjolnir.client.RelayApi
import app.mjolnir.protocol.RelayEvent
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

class CatchService(
    private val api: RelayApi,
    private val drainer: InboxDrainer,
    private val onPairRequest: suspend (RelayEvent.PairRequested) -> Unit,
    private val onPeersChanged: suspend () -> Unit,
    /** Runs after every drain (e.g. to clean the staging folder). */
    private val afterDrain: suspend () -> Unit = {},
    /** Runs on each (re)connect, not waiting for its drain; should return quickly (launch long work elsewhere). */
    private val onConnected: suspend () -> Unit = {},
    /** True as soon as the events stream says it is connected, false when it drops or this service stops. */
    private val onConnectionChange: (Boolean) -> Unit = {},
    /** Runs when the relay says [deviceId] is no longer paired (before the peer list is refreshed). */
    private val onUnpaired: (deviceId: String) -> Unit = {},
    /** Runs when a space this device is in changed (members, name, admin) or was deleted; the peer list is refreshed after it. */
    private val onSpaceChanged: (spaceId: String) -> Unit = {},
    private val onSpaceDeleted: (RelayEvent.SpaceDeleted) -> Unit = {},
    /** Runs for the events the chat list lives on: connect, space changes, the chat events themselves and presence. */
    private val onChatEvent: (RelayEvent) -> Unit = {},
    /** Runs for the guest room's events (guest joined, room ended, files downloaded by the guest). */
    private val onGuestRoomEvent: (RelayEvent) -> Unit = {},
    /** Runs when the relay says a newer app version exists (sent once per connect when this app is older). */
    private val onUpdateAvailable: (version: String) -> Unit = {},
    /** Runs for the voice rooms' events and on each (re)connect (which refreshes the room lists). */
    private val onVoiceEvent: (RelayEvent) -> Unit = {},
    /** Runs for the events the account side lives on: each (re)connect (which probes the relay's mode) and removed links. */
    private val onAccountEvent: (RelayEvent) -> Unit = {},
    /** Runs for the friends list's events: friends changed, and each (re)connect. */
    private val onFriendsEvent: (RelayEvent) -> Unit = {},
    /** Runs for the call events: ringing, answered, ended and group calls in progress. */
    private val onCallEvent: (RelayEvent) -> Unit = {},
    /** Every event, for this person's pins ([app.mjolnir.client.PinsController.onEvent]): their changes, deletions, reconnects. */
    private val onPinsEvent: (RelayEvent) -> Unit = {},
) {
    /** Collects relay events until cancelled; RelayException(UNAUTHORIZED) and any drain failure propagate. */
    suspend fun run() {
        try {
            coroutineScope {
                // Downloads run beside the events: a huge file must not hold up a ringing call or the chats. One at a time;
                // arrivals meanwhile ask for one more drain after it. A failed drain ends the events too.
                val drains = Channel<Unit>(Channel.CONFLATED)
                launch { for (request in drains) drain() }
                collect { drains.trySend(Unit) }
                drains.close()
            }
        } finally {
            onConnectionChange(false)
        }
    }

    private suspend fun collect(requestDrain: () -> Unit) {
        api.events().collect { event ->
            onPinsEvent(event)
            when (event) {
                // The calls first: the relay's replay of the calls going on follows the connect at once.
                is RelayEvent.Connected -> { onCallEvent(event); onConnectionChange(true); requestDrain(); onConnected(); onChatEvent(event); onVoiceEvent(event); onAccountEvent(event); onFriendsEvent(event) }
                is RelayEvent.Disconnected -> onConnectionChange(false)
                is RelayEvent.DeliveryArrived -> requestDrain()
                is RelayEvent.PairRequested -> onPairRequest(event)
                is RelayEvent.Paired -> onPeersChanged()
                is RelayEvent.Unpaired -> { onUnpaired(event.deviceId); onPeersChanged() }
                // A link that went when devices moved onto accounts: a one-time notice.
                is RelayEvent.LinkRemoved -> { onAccountEvent(event); onPeersChanged() }
                is RelayEvent.SpaceChanged -> { onSpaceChanged(event.spaceId); onChatEvent(event); onPeersChanged() }
                is RelayEvent.SpaceDeleted -> { onSpaceDeleted(event); onChatEvent(event); onPeersChanged() }
                // The guest joining or the room ending also changes the peer list (the guest peer comes and goes).
                is RelayEvent.GuestJoined, is RelayEvent.RoomEnded -> { onGuestRoomEvent(event); onPeersChanged() }
                is RelayEvent.Downloaded -> onGuestRoomEvent(event)
                is RelayEvent.UpdateAvailable -> onUpdateAvailable(event.version)
                is RelayEvent.ChatChanged, is RelayEvent.ChatDeleted, is RelayEvent.ChatInvitesChanged -> onChatEvent(event)
                is RelayEvent.PresenceChanged -> onChatEvent(event) // the member lists' online dots
                is RelayEvent.VoiceRoomChanged, is RelayEvent.VoiceRoomDeleted -> onVoiceEvent(event)
                // The friends list, and the DM list (a block hides a DM, an unblock brings it back).
                is RelayEvent.FriendsChanged -> { onFriendsEvent(event); onChatEvent(event) }
                is RelayEvent.CallRinging, is RelayEvent.CallAnswered, is RelayEvent.CallEnded, is RelayEvent.CallInProgress -> onCallEvent(event)
                // Personal pins from another of this person's devices: onPinsEvent (above) took it.
                is RelayEvent.PinsChanged -> Unit
            }
        }
    }

    private suspend fun drain() {
        drainer.drain()
        afterDrain()
    }
}
