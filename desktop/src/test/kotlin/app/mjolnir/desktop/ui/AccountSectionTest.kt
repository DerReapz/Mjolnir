@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package app.mjolnir.desktop.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import app.mjolnir.client.Messages
import app.mjolnir.protocol.Account
import app.mjolnir.protocol.DeviceKind
import app.mjolnir.protocol.MyDevice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AccountSectionTest {
    private val account = Account("acct-1", "sam", "Sam")
    private val thisPc = MyDevice("dev-9", "DESKTOP-4F2K", DeviceKind.PC, 0, current = true)
    private val phone = MyDevice("dev-2", "Pixel 8", DeviceKind.PHONE, 0, current = false)

    @Test fun renameDisplayName() = runComposeUiTest {
        val renames = mutableListOf<String>()
        setContent { MjolnirTheme { AccountSection(account, listOf(thisPc), onRename = { renames += it }, onChangePin = { _, _, _ -> }, onSignOutDevice = {}, onSignOut = {}) } }
        onNodeWithTag("display-name").performTextClearance()
        onNodeWithTag("display-name").performTextInput("Sam K")
        onNodeWithTag("display-name-save").performClick()
        assertEquals(listOf("Sam K"), renames)
    }

    // the username is shown but can never be edited
    @Test fun usernameReadOnly() = runComposeUiTest {
        setContent { MjolnirTheme { AccountSection(account, listOf(thisPc), onRename = {}, onChangePin = { _, _, _ -> }, onSignOutDevice = {}, onSignOut = {}) } }
        onNodeWithText(Messages.USERNAME).assertExists()
        onNodeWithText("sam").assertExists()
        onAllNodes(hasText("sam") and hasSetTextAction()).assertCountEquals(0)
    }

    // My devices: Sign out on the others; this device is marked and signs out with its own button
    @Test fun signOutOtherDevice() = runComposeUiTest {
        val signedOut = mutableListOf<MyDevice>()
        var selfOut = 0
        setContent { MjolnirTheme { AccountSection(account, listOf(thisPc, phone), onRename = {}, onChangePin = { _, _, _ -> }, onSignOutDevice = { signedOut += it }, onSignOut = { selfOut++ }) } }
        onNodeWithText(Messages.MY_DEVICES, ignoreCase = true).assertExists()
        onNodeWithText(Messages.THIS_DEVICE, substring = true).assertExists()
        onAllNodesWithText(Messages.SIGN_OUT).assertCountEquals(1) // only the phone's row
        onNodeWithTag("sign-out:dev-2").performClick()
        assertEquals(listOf(phone), signedOut)
        onNodeWithText(Messages.SIGN_OUT_OF_THIS_DEVICE).performClick()
        assertEquals(1, selfOut)
    }

    @Test fun changePinNeedsCurrent() = runComposeUiTest {
        val changes = mutableListOf<Pair<String, String>>()
        setContent { MjolnirTheme { AccountSection(account, listOf(thisPc), onRename = {}, onChangePin = { c, n, _ -> changes += c to n }, onSignOutDevice = {}, onSignOut = {}) } }
        onNodeWithTag("change-pin-open").performClick()
        onNodeWithTag("pin:${Messages.NEW_PIN}").performTextInput("482913")
        onNodeWithTag("pin:${Messages.CONFIRM_PIN}").performTextInput("482913")
        onNodeWithTag("change-pin-submit").assertIsNotEnabled().performClick()
        assertTrue(changes.isEmpty())
        onNodeWithTag("pin:${Messages.CURRENT_PIN}").performTextInput("135790")
        onNodeWithTag("change-pin-submit").assertIsEnabled().performClick()
        assertEquals(listOf("135790" to "482913"), changes)
    }

    // M7: the account screen reads the shared copy, the same words as the phone's
    @Test fun usesTheSharedCopy() = runComposeUiTest {
        setContent { MjolnirTheme { AccountSection(account, listOf(thisPc), onRename = {}, onChangePin = { _, _, _ -> }, onSignOutDevice = {}, onSignOut = {}) } }
        onNodeWithText(Messages.ACCOUNT, ignoreCase = true).assertExists()
        onNodeWithText(Messages.DISPLAY_NAME).assertExists()
        onNodeWithTag("display-name").performTextInput("!")
        onNodeWithText(Messages.SAVE_NAME).assertExists()
        onNodeWithTag("change-pin-open").performClick()
        onNodeWithText(Messages.CANCEL).assertExists()
    }

    // M2: the form waits for the relay's answer; a refusal shows why and keeps the three PINs typed
    @Test fun changePinWaitsForTheRelayAndKeepsThePinsOnRefusal() = runComposeUiTest {
        val answers = mutableListOf<(String?) -> Unit>()
        setContent { MjolnirTheme { AccountSection(account, listOf(thisPc), onRename = {}, onChangePin = { _, _, done -> answers += done }, onSignOutDevice = {}, onSignOut = {}) } }
        onNodeWithTag("change-pin-open").performClick()
        onNodeWithTag("pin:${Messages.CURRENT_PIN}").performTextInput("135790")
        onNodeWithTag("pin:${Messages.NEW_PIN}").performTextInput("482913")
        onNodeWithTag("pin:${Messages.CONFIRM_PIN}").performTextInput("482913")
        onNodeWithTag("change-pin-submit").performClick()
        onNodeWithTag("change-pin-submit").assertIsNotEnabled() // waiting for the relay
        assertEquals(1, answers.size)

        answers.single()("Wrong username or PIN")
        waitForIdle()
        onNodeWithText("Wrong username or PIN").assertExists()
        onNodeWithTag("change-pin-submit").assertIsEnabled() // all three PINs are still there

        onNodeWithTag("change-pin-submit").performClick()
        answers.last()(null)
        waitForIdle()
        onAllNodes(hasTestTag("change-pin-submit")).assertCountEquals(0) // closed once the relay took it
        onNodeWithTag("change-pin-open").assertExists()
    }
}
