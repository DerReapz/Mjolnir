@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package app.mjolnir.desktop.ui

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import app.mjolnir.client.FakeRelayApi
import app.mjolnir.client.Messages
import app.mjolnir.client.RelayMode
import app.mjolnir.client.RelayUpdateUi
import app.mjolnir.desktop.AppController
import app.mjolnir.desktop.SettingsDraft
import app.mjolnir.desktop.offlineUpdater
import app.mjolnir.protocol.Account
import app.mjolnir.protocol.RelayUpdateState
import app.mjolnir.protocol.RelayUpdateStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Settings → Update relay: only the relay's admin sees it, and nothing is sent before they confirm. */
class RelayUpdateRowTest {
    @TempDir lateinit var dir: File
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val api = FakeRelayApi().apply {
        relayMode = RelayMode.FRIENDS
        relayUpdate = { RelayUpdateStatus(RelayUpdateState.RUNNING, "1.0.254") }
    }

    @AfterTest fun stop() = scope.cancel()

    private fun signedIn(relayAdmin: Boolean): AppController {
        api.account = Account("acct-1", "sam", "Sam", relayAdmin = relayAdmin)
        val save = File(dir, "save").path.replace("\\", "\\\\")
        File(dir, "config.json").writeText("""{"relayUrl":"https://a.example","deviceId":"d1","token":"t","deviceName":"PC","saveDir":"$save"}""")
        val c = AppController(dir, scope, newUpdater = { offlineUpdater(dir, it) }) { _, _ -> api }
        runBlocking { c.account.applyMode(RelayMode.FRIENDS) }
        return c
    }

    @Test fun theAdminConfirmsFirst() = runComposeUiTest {
        val c = signedIn(relayAdmin = true)
        setContent { MjolnirTheme { SettingsTab(c) } }
        waitUntil(timeoutMillis = 5_000) { c.relayUpdate.state.value.version != null }
        onNodeWithText("Relay 1.0.254 ·").assertExists()

        onNodeWithText("Update relay").performClick()
        onNodeWithText("Update the relay?").assertExists()
        onNodeWithText("If there is a new version, everyone is disconnected for a minute or two and calls end.").assertExists()
        onNodeWithText("Cancel").performClick()
        onNodeWithText("Update the relay?").assertDoesNotExist()
        assertEquals(0, api.relayUpdatesStarted)

        onNodeWithText("Update relay").performClick()
        onNodeWithText("Update").performClick()
        onNodeWithText("Update the relay?").assertDoesNotExist()
        waitUntil(timeoutMillis = 5_000) { api.relayUpdatesStarted == 1 }
        waitUntil(timeoutMillis = 5_000) { c.relayUpdate.state.value.busy }
        onNodeWithText("Checking for a relay update…").assertExists()
        onNodeWithText("Update relay").assertIsNotEnabled()
    }

    @Test fun nobodyElseSeesIt() = runComposeUiTest {
        val c = signedIn(relayAdmin = false)
        setContent { MjolnirTheme { SettingsTab(c) } }
        waitForIdle()
        onNodeWithText("Check for updates").assertExists()
        onNodeWithText("Update relay").assertDoesNotExist()
    }

    @Test fun theResultIsShownBesideIt() = runComposeUiTest {
        val draft = SettingsDraft("https://relay.example.com", "PC", "C:\\x", true, true, true, true)
        setContent {
            MjolnirTheme {
                SettingsTabContent(
                    draft, {}, null, RelayTest.Idle, {}, {}, null, {}, {},
                    updateCheck = "Up to date (1.0.255)", relayUpdate = RelayUpdateUi("1.0.255", Messages.relayUpdated("1.0.255")),
                )
            }
        }
        onNodeWithText("Up to date (1.0.255)").assertExists()
        onNodeWithText("Relay updated to 1.0.255").assertExists()
    }
}
