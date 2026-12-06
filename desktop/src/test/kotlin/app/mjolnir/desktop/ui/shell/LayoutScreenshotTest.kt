package app.mjolnir.desktop.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.rightClick
import app.mjolnir.desktop.ui.ChatsActions
import app.mjolnir.desktop.ui.ChatsTabContent
import app.mjolnir.desktop.ui.ChatsUi
import app.mjolnir.desktop.ui.Forge
import app.mjolnir.desktop.ui.MjolnirTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import org.jetbrains.skia.EncodedImageFormat

/**
 * Renders the server view and Home offscreen with the artboards' sample data, at the artboards' 1280 px and at the
 * smallest window (800×600), into `build/screenshots/` for comparing with DesktopServer and DesktopHome.
 */
class LayoutScreenshotTest {
    private val out = File("build/screenshots").apply { mkdirs() }

    private fun render(name: String, width: Int, height: Int, content: @Composable () -> Unit): File {
        val file = File(out, name)
        ImageComposeScene(width, height, Density(1f)) { MjolnirTheme { content() } }.use { scene ->
            scene.render(0)
            scene.render(100_000_000) // a second frame, once the lists have laid out
            val image = scene.render(200_000_000)
            file.writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
        }
        return file
    }

    @Composable
    private fun Window(selected: RailSelection, ui: ChatsUi) {
        Row(Modifier.fillMaxSize().background(Forge.background)) {
            Rail(
                home = true, homeBadge = 2,
                servers = listOf(RailServer("ht", "Home Test"), RailServer("dc", "Dungeon Crew", 4), RailServer("w", "Work")),
                selected = selected, onHome = {}, onServer = {}, onAdd = {}, onSend = {},
            )
            Box(Modifier.width(1.dp).fillMaxHeight().background(Forge.border))
            Box(Modifier.weight(1f).fillMaxHeight()) { ChatsTabContent(ui, ChatsActions(), now = { LayoutSamples.NOW }) }
        }
    }

    @Test fun serverAndHomeRender() {
        val files = listOf(
            render("stage3-desktop-server.png", 1280, 800) { Window(RailSelection.Server("ht"), LayoutSamples.serverUi()) },
            render("stage3-desktop-home.png", 1280, 800) { Window(RailSelection.Home, LayoutSamples.homeUi()) },
            render("stage3-desktop-server-800x600.png", 800, 600) { Window(RailSelection.Server("ht"), LayoutSamples.serverUi()) },
            render("stage3-desktop-home-800x600.png", 800, 600) { Window(RailSelection.Home, LayoutSamples.homeUi()) },
        )
        for (f in files) assertTrue(f.length() > 10_000, "${f.name} rendered")
    }

    /** Item 3: the channel menu open on a channel (right-click on #screenshots), at the artboards' 1280 × 800. */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test fun channelMenuRenders() = androidx.compose.ui.test.runDesktopComposeUiTest(1280, 800) {
        setContent { MjolnirTheme { Window(RailSelection.Server("ht"), LayoutSamples.serverUi(selected = "c-shots")) } }
        onNodeWithText("# announcements").performMouseInput { rightClick(center) }
        onNodeWithContentDescription(app.mjolnir.client.Messages.CHANNEL_OPTIONS).fetchSemanticsNode()
        val image = onRoot().captureToImage().asSkiaBitmap()
        val file = File(out, "channel-menu.png")
        file.writeBytes(org.jetbrains.skia.Image.makeFromBitmap(image).encodeToData(EncodedImageFormat.PNG)!!.bytes)
        assertTrue(file.length() > 10_000, "rendered")
        assertTrue(image.width == 1280 && image.height == 800, "1280 × 800, got ${image.width} × ${image.height}")
    }
}

