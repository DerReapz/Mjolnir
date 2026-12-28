package app.mjolnir.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/** Turns the Share panel entry on or off for real; run by desktop/share-target/test/run.ps1 with an installed app folder. */
@EnabledIfEnvironmentVariable(named = "MJOLNIR_SHARE_TEST_APP", matches = ".+")
class ShareMenuWindowsTest {
    @Test fun setsTheEntry() {
        val app = File(System.getenv("MJOLNIR_SHARE_TEST_APP"))
        val dir = shareMenuDir(File(app, "app/resources").path)
        val on = System.getenv("MJOLNIR_SHARE_TEST_ON") == "true"
        assertEquals(ShareMenuResult.OK, setShareMenu(on, mayAsk = true, dir = dir, exePath = File(app, "Mjolnir.exe").path, version = "1.0.999"))
        // As at the next start: nothing to ask, nothing to change.
        if (on) assertEquals(ShareMenuResult.OK, setShareMenu(true, mayAsk = false, dir = dir, exePath = File(app, "Mjolnir.exe").path, version = "1.0.999"))
    }
}
