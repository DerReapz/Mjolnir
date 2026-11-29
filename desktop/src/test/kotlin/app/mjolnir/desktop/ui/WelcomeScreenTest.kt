@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package app.mjolnir.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import app.mjolnir.client.AccountState
import app.mjolnir.client.Messages
import app.mjolnir.client.accountError
import app.mjolnir.protocol.Account
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WelcomeScreenTest {
    // Create account checks the two PINs match before anything is sent
    @Test fun createNeedsMatchingPins() = runComposeUiTest {
        val creates = mutableListOf<Triple<String, String?, String>>()
        setContent { MjolnirTheme { WelcomeScreen(AccountState.SignedOut(), "https://relay.example.com", onCreate = { u, d, p -> creates += Triple(u, d, p) }, onSignIn = { _, _ -> }, onChangeRelay = {}) } }
        onNodeWithText(Messages.WELCOME).assertExists()
        onNodeWithTag("mode-create").performClick()
        onNodeWithTag("username").performTextInput("Sam.K")
        onNodeWithTag("pin:${Messages.PIN}").performTextInput("135790")
        onNodeWithTag("pin:${Messages.CONFIRM_PIN}").performTextInput("135791")
        onNodeWithText(Messages.PIN_MISMATCH).assertExists()
        onNodeWithTag("welcome-submit").assertIsNotEnabled().performClick()
        assertTrue(creates.isEmpty())
        onNodeWithTag("pin:${Messages.CONFIRM_PIN}").performTextClearance()
        onNodeWithTag("pin:${Messages.CONFIRM_PIN}").performTextInput("1a35-790") // digits only
        onAllNodesWithText(Messages.PIN_MISMATCH).assertCountEquals(0)
        onNodeWithTag("welcome-submit").assertIsEnabled().performClick()
        // the username is lower-cased as typed; an empty display name is left to the relay
        assertEquals(listOf(Triple<String, String?, String>("sam.k", null, "135790")), creates)
    }

    // an obvious PIN is flagged at once, as the relay would refuse it
    @Test fun weakPinHint() = runComposeUiTest {
        setContent { MjolnirTheme { WelcomeScreen(AccountState.SignedOut(), "https://relay.example.com", onCreate = { _, _, _ -> }, onSignIn = { _, _ -> }, onChangeRelay = {}) } }
        onNodeWithTag("mode-create").performClick()
        onNodeWithTag("username").performTextInput("sam")
        onNodeWithTag("pin:${Messages.PIN}").performTextInput("123456")
        onNodeWithTag("pin:${Messages.CONFIRM_PIN}").performTextInput("123456")
        onNodeWithText(Messages.accountError("weak_pin")).assertExists()
        onNodeWithTag("welcome-submit").assertIsNotEnabled()
    }

    // the relay's lockout is shown with its minutes; the relay address can be changed from here
    @Test fun lockedMessageShown() = runComposeUiTest {
        val signIns = mutableListOf<Pair<String, String>>()
        var relayChanges = 0
        setContent {
            MjolnirTheme {
                WelcomeScreen(
                    AccountState.SignedOut(), "https://relay.example.com", onCreate = { _, _, _ -> }, onSignIn = { u, p -> signIns += u to p },
                    onChangeRelay = { relayChanges++ }, error = Messages.accountError("locked", 15),
                )
            }
        }
        onNodeWithText("Too many tries. Try again in 15 min.").assertExists()
        onNodeWithText("https://relay.example.com", substring = true).assertExists()
        onNodeWithTag("change-relay").performClick()
        assertEquals(1, relayChanges)
        onNodeWithTag("mode-signin").performClick()
        onNodeWithTag("username").performTextInput("sam")
        onNodeWithTag("pin:${Messages.PIN}").performTextInput("482913")
        onNodeWithTag("welcome-submit").performClick()
        assertEquals(listOf("sam" to "482913"), signIns)
    }

    // after an admin's reset, sign-in says who reset it, and the Change PIN screen asks for a new one
    @Test fun resetNoticeShownAtSignIn() = runComposeUiTest {
        val changes = mutableListOf<String>()
        var state: AccountState by mutableStateOf(AccountState.SignedOut(resetBy = "Alex"))
        setContent {
            MjolnirTheme {
                when (val s = state) {
                    is AccountState.MustChangePin -> MustChangePinScreen(s.account, onChangePin = { changes += it })
                    else -> WelcomeScreen(s, "https://relay.example.com", onCreate = { _, _, _ -> }, onSignIn = { _, _ -> }, onChangeRelay = {})
                }
            }
        }
        onNodeWithText(Messages.pinResetBy("Alex")).assertExists()
        state = AccountState.MustChangePin(Account("acct-1", "sam", "Sam", mustChangePin = true, pinResetBy = "Alex"))
        onNodeWithText(Messages.pinResetBy("Alex")).assertExists()
        onNodeWithTag("pin:${Messages.NEW_PIN}").performTextInput("482913")
        onNodeWithTag("pin:${Messages.CONFIRM_PIN}").performTextInput("482914")
        onNodeWithText(Messages.PIN_MISMATCH).assertExists()
        onNodeWithTag("change-pin-submit").assertIsNotEnabled()
        onNodeWithTag("pin:${Messages.CONFIRM_PIN}").performTextClearance()
        onNodeWithTag("pin:${Messages.CONFIRM_PIN}").performTextInput("482913")
        onNodeWithTag("change-pin-submit").performClick()
        assertEquals(listOf("482913"), changes)
    }
}
