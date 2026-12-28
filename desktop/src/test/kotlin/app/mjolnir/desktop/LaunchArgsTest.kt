package app.mjolnir.desktop

import java.io.File
import kotlin.test.*

class LaunchArgsTest {
    @Test fun noFlagIsAForegroundStart() {
        val a = parseLaunchArgs(arrayOf("a.txt", " "))
        assertFalse(a.background)
        assertEquals(listOf(File("a.txt").absolutePath), a.paths)
    }

    @Test fun backgroundFlagIsRecognisedAndNotAPath() {
        val a = parseLaunchArgs(arrayOf(BACKGROUND_FLAG))
        assertTrue(a.background)
        assertTrue(a.paths.isEmpty())
    }

    // The Windows Share panel starts Mjolnir with links or text, Explorer with paths.
    @Test fun sharedLinksAndTextAreNotPaths() {
        val shared = "$SHARED_TEXT_PREFIX" + "look:\nhttps://b.example/x"
        val a = parseLaunchArgs(arrayOf("https://a.example/?q=1&r=%22", "a.txt", shared, "HTTP://C.example"))
        assertEquals(listOf("https://a.example/?q=1&r=%22", File("a.txt").absolutePath, shared, "HTTP://C.example"), a.paths)
        val items = launchItems(a.paths)
        assertEquals(listOf(File("a.txt").absoluteFile), items.files)
        assertEquals("https://a.example/?q=1&r=%22\nlook:\nhttps://b.example/x\nHTTP://C.example", items.text)
    }

    @Test fun onlyWebLinksAreLinks() {
        for (other in listOf("javascript:alert(1)", "file:///C:/x", "mailto:a@b.c", "httpx://a")) assertNull(launchItems(parseLaunchArgs(arrayOf(other)).paths).text, other)
        assertNull(launchItems(emptyList()).text)
    }

    @Test fun coldStartShowsTheWindowUnlessInBackground() {
        assertTrue(showWindowAtStart(background = false, needsRelay = false)) // Start menu
        assertFalse(showWindowAtStart(background = true, needsRelay = false)) // sign-in
        assertTrue(showWindowAtStart(background = true, needsRelay = true)) // nothing to run on yet: Settings
    }
}
