@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package app.mjolnir.desktop.ui

import app.mjolnir.client.Messages

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import app.mjolnir.desktop.SettingsDraft
import kotlin.test.Test
import kotlin.test.assertEquals

class SettingsTabTest {
    private val draft = SettingsDraft("https://relay.example.com", "DESKTOP-4F2K", "C:\\Users\\you\\Downloads\\Mjolnir", true, true, true, true)

    @Test fun fourCardsAndTheBottomRow() = runComposeUiTest {
        setContent { MjolnirTheme { SettingsTabContent(draft, {}, null, RelayTest.Idle, {}, {}, null, {}, {}) } }
        for (title in listOf("Connection", "This PC", "Receiving", "Windows")) onAllNodesWithText(title, ignoreCase = true).assertCountEquals(1)
        onNodeWithText("This is the name your other devices and guests see.").assertExists()
        onNodeWithText("Open received links in my browser straight away").assertExists()
        onNodeWithText("Start Mjolnir when I sign in to Windows").assertExists()
        onNodeWithText("Show Mjolnir in Explorer's Send to menu").assertExists()
        onNodeWithText("Keep running in the tray when I close this window").assertExists()
        onNodeWithText("Mjolnir $APP_VERSION", substring = true).assertExists()
    }

    // Only a build that carries the signed package can offer it.
    @Test fun shareMenuBoxOnlyWhenAvailable() = runComposeUiTest {
        var available by mutableStateOf(false); var d by mutableStateOf(draft)
        setContent { MjolnirTheme { SettingsTabContent(d, { d = it }, null, RelayTest.Idle, {}, {}, null, {}, {}, shareMenuAvailable = available) } }
        onAllNodesWithText("Show Mjolnir in the Windows Share menu").assertCountEquals(0)
        available = true
        onNodeWithText("Show Mjolnir in the Windows Share menu").performClick()
        assertEquals(true, d.shareMenu)
    }

    // Item 2: Settings → Keep recent clips: the choices, what the cache holds, Clear clips; a pick applies at once.
    @Test fun keepRecentClipsCard() = runComposeUiTest {
        val gb = 1L shl 30
        var cap by mutableStateOf(gb)
        val picked = mutableListOf<Long>(); var cleared = 0
        setContent {
            MjolnirTheme {
                SettingsTabContent(
                    draft, {}, null, RelayTest.Idle, {}, {}, null, {}, {},
                    clipsCard = { ClipCacheSection(cap, 300L shl 20, onPick = { picked += it; cap = it }, onClear = { cleared++ }) },
                )
            }
        }
        onNodeWithText(Messages.keepRecentClips(gb)).assertExists()
        onNodeWithText(Messages.KEEP_RECENT_CLIPS_NOTE).assertExists()
        onNodeWithText(Messages.clipsUsing(300L shl 20)).assertExists()
        for (label in listOf("512 MB", "1 GB", "2 GB", "5 GB")) onNodeWithText(label).assertExists()
        onNodeWithText("2 GB").performClick()
        assertEquals(listOf(2 * gb), picked)
        onNodeWithText(Messages.keepRecentClips(2 * gb)).assertExists()
        onNodeWithText(Messages.CLEAR_CLIPS).performClick()
        assertEquals(1, cleared)
    }

    @Test fun testResultsAreShownAsMockedUp() = runComposeUiTest {
        var result by mutableStateOf<RelayTest>(RelayTest.Ok(38))
        setContent { MjolnirTheme { SettingsTabContent(draft, {}, null, result, {}, {}, null, {}, {}) } }
        onNodeWithText("Connected · 38 ms").assertExists()
        result = RelayTest.Failed("Couldn't reach the relay")
        onNodeWithText("Couldn't reach the relay").assertExists()
        result = RelayTest.Testing
        onNodeWithText("Testing…").assertExists()
    }

    @Test fun buttonsCallBack() = runComposeUiTest {
        var tests = 0; var saves = 0; var licences = 0
        setContent { MjolnirTheme { SettingsTabContent(draft, {}, null, RelayTest.Idle, { tests++ }, {}, null, { licences++ }, { saves++ }) } }
        onNodeWithText("Test").performClick(); onNodeWithText("Save").performClick(); onNodeWithText("Open-source licences").performClick()
        assertEquals(Triple(1, 1, 1), Triple(tests, saves, licences))
    }

    @Test fun idleStatusLineShowsTheLiveRelayStatus() = runComposeUiTest {
        var live by mutableStateOf(app.mjolnir.desktop.RelayStatus.CONNECTED)
        setContent { MjolnirTheme { SettingsTabContent(draft, {}, null, RelayTest.Idle, {}, {}, null, {}, {}, liveStatus = live) } }
        onNodeWithText("Connected").assertExists()
        live = app.mjolnir.desktop.RelayStatus.CONNECTING
        onNodeWithText("Connecting…").assertExists()
        live = app.mjolnir.desktop.RelayStatus.NOT_SET
        onNodeWithText("Relay not set").assertExists()
    }

    @Test fun afterATestTheResultReplacesTheLiveStatus() = runComposeUiTest {
        setContent { MjolnirTheme { SettingsTabContent(draft, {}, null, RelayTest.Ok(12), {}, {}, null, {}, {}, liveStatus = app.mjolnir.desktop.RelayStatus.CONNECTING) } }
        onNodeWithText("Connected · 12 ms").assertExists()
        onAllNodesWithText("Connecting…").assertCountEquals(0)
    }

    @Test fun checkForUpdatesLinkAndResult() = runComposeUiTest {
        var checks = 0
        var result by mutableStateOf<String?>(null)
        setContent { MjolnirTheme { SettingsTabContent(draft, {}, null, RelayTest.Idle, {}, {}, null, {}, {}, version = "1.0.177", updateCheck = result, onCheckUpdates = { checks++ }) } }
        onNodeWithText("Mjolnir 1.0.177", substring = true).assertExists()
        onNodeWithText("Check for updates").performClick()
        assertEquals(1, checks)
        result = "Checking for updates…"
        onNodeWithText("Checking for updates…").assertExists()
        onNodeWithText("Check for updates").performClick() // ignored while a check runs
        assertEquals(1, checks)
        result = "Mjolnir is up to date (1.0.177)."
        onNodeWithText("Mjolnir is up to date (1.0.177).").assertExists()
    }
}
