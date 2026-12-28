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
        fun set(on: Boolean, mayAsk: Boolean) = setShareMenu(on, mayAsk, dir, File(app, "Mjolnir.exe").path, "1.0.999", exec = ::runAndPrint)
        assertEquals(ShareMenuResult.OK, set(on, mayAsk = true))
        // As at the next start: nothing to ask, nothing to change.
        if (on) assertEquals(ShareMenuResult.OK, set(true, mayAsk = false))
    }

    /** As [runProcess], but what PowerShell said (why it failed) lands in a file that run.ps1 prints. */
    private fun runAndPrint(command: List<String>): Int {
        val p = ProcessBuilder(command).redirectErrorStream(true).start()
        val said = p.inputStream.readBytes().decodeToString().trim()
        return p.waitFor().also { File(System.getenv("RUNNER_TEMP"), "share-menu.log").appendText("exit $it $said\n") }
    }
}
