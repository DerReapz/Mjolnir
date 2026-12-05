@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package app.mjolnir.desktop.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.down
import androidx.compose.ui.test.up
import androidx.compose.ui.test.center
import androidx.compose.ui.test.runComposeUiTest
import app.mjolnir.client.Messages
import app.mjolnir.client.voice.ActiveVoice
import app.mjolnir.client.voice.VoiceState
import app.mjolnir.desktop.voice.PLAYOUT_PRIME_BYTES
import app.mjolnir.desktop.voice.bytesToPcm
import app.mjolnir.desktop.voice.playoutPadBytes
import app.mjolnir.desktop.voice.pcmToBytes
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.Peer
import app.mjolnir.protocol.Space
import app.mjolnir.protocol.VoiceRoom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals

class VoiceUiTest {
    private val me = Peer("me", "This PC", DeviceKind.PC)
    private val sam = Peer("sam", "Sam", DeviceKind.PC)
    private val pixel = Peer("px", "Pixel 8", DeviceKind.PHONE)
    private val space = Space("s1", "Friends", "px", listOf(me, sam, pixel))
    private val lounge = VoiceRoom("r1", "s1", "Lounge", "me", listOf(sam, pixel))
    private val loungeWithMe = lounge.copy(participants = listOf(me, sam, pixel))

    @kotlin.test.AfterTest fun resetTextFocus() = TextInputFocus.clear()

    private fun active(
        state: VoiceState = VoiceState.Live, speaking: Set<String> = emptySet(), muted: Boolean = false, talking: Boolean = false, openMic: Boolean = false,
        mutedIds: Set<String> = emptySet(),
    ) = ActiveVoice("r1", "Lounge", state, speaking, muted, talking, openMic, mutedIds)

    private fun voice(
        supported: Boolean = true, rooms: List<VoiceRoom> = listOf(lounge), active: ActiveVoice? = null, notice: String? = null,
        server: Space = space,
    ) = VoiceUi(supported, listOf(server), mapOf("s1" to rooms), active, notice)

    private fun ComposeUiTest.show(voice: VoiceUi, log: MutableList<String> = mutableListOf(), admin: Set<String> = emptySet()) = setContent {
        // The key handler lives on the window (MainWindow); this box stands in for it, holding the focus.
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { focus.requestFocus() }
        MjolnirTheme { Box(Modifier.fillMaxSize().focusRequester(focus).focusable().onPreviewKeyEvent { pushToTalkKey(it, voice.active, { t -> log += "talking $t" }) }) {
            ChatsTabContent(
                ChatsUi(emptyList(), emptyList(), emptyMap(), "me", admin, null, emptyList(), emptyList(), { it.name }, notice = null, voice = voice, server = "s1"),
                ChatsActions(voice = VoiceActions(
                    onJoin = { log += "join ${it.name}" }, onLeave = { log += "leave" }, onMute = { log += "mute $it" },
                    onTalking = { log += "talking $it" }, onOpenMic = { log += "openMic $it" },
                    onCreateRoom = { s, n -> log += "create $s $n" },
                    onRename = { r, n -> log += "rename ${r.name} $n" }, onDelete = { log += "delete ${it.name}" }, onDismissNotice = { log += "dismiss" },
                )),
            )
        } }
    }

    @Test fun spaceShowsVoiceRoomsWithParticipants() = runComposeUiTest {
        show(voice())
        onNodeWithText("Voice").assertExists()
        onNodeWithText("Lounge").assertExists()
        // The people inside, under the room (the member pane lists them too, further right).
        for (name in listOf("Sam", "Pixel 8")) assertEquals(true, onAllNodesWithText(name).fetchSemanticsNodes().any { it.boundsInRoot.right < 300f })
        onNodeWithText("2/8").assertExists()
        onNodeWithContentDescription("Lounge — Sam, Pixel 8").assertExists()
    }

    @Test fun clickingARoomJoinsIt() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(voice(), log)
        onNodeWithText("Lounge").performClick()
        assertEquals(listOf("join Lounge"), log)
    }

    @Test fun hiddenWhenTheRelayHasNoVoice() = runComposeUiTest {
        show(voice(supported = false))
        onAllNodesWithText("Voice").assertCountEquals(0)
        onAllNodesWithText("Lounge").assertCountEquals(0)
    }

    @Test fun panelShowsParticipantsRingAndMuteIcon() = runComposeUiTest {
        show(voice(rooms = listOf(loungeWithMe), active = active(speaking = setOf("sam"), muted = true)))
        assertEquals(true, onAllNodesWithText("This PC").fetchSemanticsNodes().isNotEmpty()) // in the room's list (and the member pane)
        onAllNodesWithContentDescription("Speaking").assertCountEquals(1)
        onAllNodesWithContentDescription("Muted").assertCountEquals(1)
    }

    @Test fun panelShowsWhoElseIsMuted() = runComposeUiTest {
        // Not this device (it is unmuted): Sam, as the relay says.
        show(voice(rooms = listOf(loungeWithMe), active = active(mutedIds = setOf("sam"))))
        onAllNodesWithContentDescription("Muted").assertCountEquals(1)
    }

    @Test fun panelShowsEveryMutedPerson() = runComposeUiTest {
        show(voice(rooms = listOf(loungeWithMe), active = active(muted = true, mutedIds = setOf("me", "sam", "px"))))
        onAllNodesWithContentDescription("Muted").assertCountEquals(3)
    }

    @Test fun muteAndLeaveCallTheController() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(voice(rooms = listOf(loungeWithMe), active = active()), log)
        onNodeWithContentDescription(Messages.MUTE_MICROPHONE).performClick() // the user panel
        onNodeWithContentDescription(Messages.LEAVE_VOICE_CALL).performClick() // the Voice connected bar
        assertEquals(listOf("mute true", "leave"), log)
    }

    @Test fun mutedShowsUnmute() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(voice(rooms = listOf(loungeWithMe), active = active(muted = true)), log)
        onNodeWithContentDescription(Messages.UNMUTE_MICROPHONE).performClick()
        assertEquals(listOf("mute false"), log)
    }

    @Test fun talkingModeToggleAndHeadphonesHint() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(voice(rooms = listOf(loungeWithMe), active = active()), log)
        onAllNodesWithText(Messages.USE_HEADPHONES).assertCountEquals(0)
        onNodeWithText("Open mic").performClick()
        assertEquals(listOf("openMic true"), log)
    }

    @Test fun openMicShowsHeadphonesHintAndNoTalkButton() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(voice(rooms = listOf(loungeWithMe), active = active(openMic = true)), log)
        onNodeWithText("Use headphones to avoid echo").assertExists()
        onAllNodesWithText("Hold ` to talk").assertCountEquals(0)
        onNodeWithText("Push to talk").performClick()
        assertEquals(listOf("openMic false"), log)
    }

    @Test fun holdingTheButtonTalks() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(voice(rooms = listOf(loungeWithMe), active = active()), log)
        onNodeWithText("Hold ` to talk").performTouchInput { down(center) }
        assertEquals(listOf("talking true"), log)
        onNodeWithText("Hold ` to talk").performTouchInput { up() }
        assertEquals(listOf("talking true", "talking false"), log)
    }

    @Test fun backtickKeyHoldsToTalk() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(voice(rooms = listOf(loungeWithMe), active = active()), log)
        onRoot().performKeyInput { keyDown(Key.Grave) }
        assertEquals(listOf("talking true"), log)
        onRoot().performKeyInput { keyUp(Key.Grave) }
        assertEquals(listOf("talking true", "talking false"), log)
    }

    @Test fun backtickIsLeftAloneOnOpenMic() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(voice(rooms = listOf(loungeWithMe), active = active(openMic = true)), log)
        onRoot().performKeyInput { keyDown(Key.Grave); keyUp(Key.Grave) }
        assertEquals(emptyList(), log)
    }

    @Test fun backtickIsLeftAloneOutOfVoice() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(voice(), log)
        onRoot().performKeyInput { keyDown(Key.Grave); keyUp(Key.Grave) }
        assertEquals(emptyList(), log)
    }

    @Test fun backtickRepeatsDoNotCallAgainWhileTalking() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(voice(rooms = listOf(loungeWithMe), active = active(talking = true)), log)
        onRoot().performKeyInput { keyDown(Key.Grave) }
        assertEquals(emptyList(), log)
    }

    @Test fun reconnectingAndEndedMessagesShow() = runComposeUiTest {
        show(voice(rooms = listOf(loungeWithMe), active = active(state = VoiceState.Reconnecting)))
        onNodeWithText("Reconnecting…").assertExists()
    }

    @Test fun endedMessageShowsAndDismisses() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(voice(notice = "You left Lounge (connection lost)"), log)
        onNodeWithText("You left Lounge (connection lost)").assertExists()
        onNodeWithContentDescription("Dismiss").performClick()
        assertEquals(listOf("dismiss"), log)
    }

    @Test fun audioErrorShowsInline() = runComposeUiTest {
        show(voice(notice = Messages.voiceEnded("audio_error", "Lounge")))
        onNodeWithText("Can't use the microphone or speaker.").assertExists()
    }

    @Test fun newVoiceRoomCreates() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(voice(), log)
        onNodeWithText("New voice channel").performClick()
        onNode(hasSetTextAction()).performTextInput("Games")
        onNodeWithText("Create").performClick()
        assertEquals(listOf("create s1 Games"), log)
    }

    @Test fun pcmConvertsToLittleEndianBytesAndBack() {
        val pcm = shortArrayOf(0, 1, -1, 32767, -32768, 0x1234)
        val bytes = pcmToBytes(pcm)
        assertEquals(0x34, bytes[10].toInt())
        assertEquals(0x12, bytes[11].toInt())
        val back = ShortArray(pcm.size)
        bytesToPcm(bytes, bytes.size, back)
        assertContentEquals(pcm, back)
    }

    /** The speaker line starts with 60 ms of silence queued and is topped back up whenever it would drop under 40 ms. */
    @Test fun playoutKeepsTheLineAboveTwoFrames() {
        val frame = 1_920 // 20 ms of 48 kHz 16-bit mono
        assertEquals(3 * frame, PLAYOUT_PRIME_BYTES)
        // Empty (just underran): silence up to 60 ms with this frame.
        assertEquals(2 * frame, playoutPadBytes(queuedBytes = 0))
        // 10 ms left: with this frame 30 ms, under 40 ms: padded to 60 ms.
        assertEquals(frame + frame / 2, playoutPadBytes(queuedBytes = frame / 2))
        // 30 ms left: this frame makes 50 ms, enough.
        assertEquals(0, playoutPadBytes(queuedBytes = frame + frame / 2))
        assertEquals(0, playoutPadBytes(queuedBytes = 5 * frame))
        // Whole samples only.
        assertEquals(0, playoutPadBytes(queuedBytes = 3) % 2)
    }

    @Test fun trayTooltipNamesTheRoom() {
        assertEquals("Mjolnir", trayTooltip("Mjolnir", null))
        assertEquals("In voice: Lounge", trayTooltip("Mjolnir", "Lounge"))
    }

    private val other = lounge.copy(creatorId = "sam")

    @Test fun roomOptionsShownToCreator() = runComposeUiTest {
        show(voice())
        onNodeWithContentDescription("Room options: Lounge").assertExists()
    }

    @Test fun roomOptionsShownToSpaceAdmin() = runComposeUiTest {
        show(voice(rooms = listOf(other), server = space.copy(adminId = "me")), admin = setOf("s1"))
        onNodeWithContentDescription("Room options: Lounge").assertExists()
    }

    @Test fun roomOptionsHiddenForOthers() = runComposeUiTest {
        show(voice(rooms = listOf(other)))
        onAllNodesWithContentDescription("Room options: Lounge").assertCountEquals(0)
    }

    @Test fun renameCallsTheController() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(voice(), log)
        onNodeWithContentDescription("Room options: Lounge").performClick()
        onNodeWithText("Rename").performClick()
        onNode(hasSetTextAction()).performTextReplacement("Lounge 2")
        onNodeWithText("Save").performClick()
        assertEquals(listOf("rename Lounge Lounge 2"), log)
    }

    @Test fun deleteAsksThenCallsTheController() = runComposeUiTest {
        val log = mutableListOf<String>()
        show(voice(), log)
        onNodeWithContentDescription("Room options: Lounge").performClick()
        onNodeWithText("Delete").performClick()
        onNodeWithText("Delete Lounge? Anyone in it is disconnected.").assertExists()
        assertEquals(emptyList(), log)
        onNodeWithText("Delete").performClick()
        assertEquals(listOf("delete Lounge"), log)
    }

    @Test fun backtickTypesInATextFieldInsteadOfTalking() = runComposeUiTest {
        val log = mutableListOf<String>()
        var text by mutableStateOf("")
        setContent {
            val focus = remember { FocusRequester() }
            MjolnirTheme {
                Box(Modifier.fillMaxSize().focusable().onPreviewKeyEvent { pushToTalkKey(it, active(), { t -> log += "talking $t" }) }) {
                    ForgeInput(text, { text = it }, modifier = Modifier.focusRequester(focus))
                    LaunchedEffect(Unit) { focus.requestFocus() }
                }
            }
        }
        waitForIdle()
        onNode(hasSetTextAction()).performKeyInput { keyDown(Key.Grave); keyUp(Key.Grave) }
        assertEquals(emptyList(), log)
    }

    @Test fun releaseStillEndsTalkingInATextField() = runComposeUiTest {
        val log = mutableListOf<String>()
        TextInputFocus.set(Any(), true)
        setContent {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            Box(Modifier.fillMaxSize().focusRequester(focus).focusable().onPreviewKeyEvent { pushToTalkKey(it, active(talking = true), { t -> log += "talking $t" }) })
        }
        waitForIdle()
        onRoot().performKeyInput { keyDown(Key.Grave) }
        assertEquals(emptyList(), log)
        onRoot().performKeyInput { keyUp(Key.Grave) }
        assertEquals(listOf("talking false"), log)
    }
}
