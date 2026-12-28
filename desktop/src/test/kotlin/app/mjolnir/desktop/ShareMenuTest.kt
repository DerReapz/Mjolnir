package app.mjolnir.desktop

import java.io.File
import java.util.Base64
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

class ShareMenuTest {
    private fun script(cmd: List<String>) = String(Base64.getDecoder().decode(cmd.last()), Charsets.UTF_16LE)

    @Test fun offeredOnlyByAnInstalledBuildWithThePackage(@TempDir dir: File) {
        assertNull(shareMenuDir(null)); assertNull(shareMenuDir(dir.path))
        val share = File(dir, "share").apply { mkdirs() }
        File(share, "Mjolnir.msix").writeText("x"); assertNull(shareMenuDir(dir.path)) // no certificate to trust
        File(share, "Mjolnir.cer").writeText("x"); assertEquals(share, shareMenuDir(dir.path))
    }

    @Test fun registersForTheInstallFolderAndEscapesQuotes() {
        val cmd = shareMenuCommand(true, mayAsk = true, dir = File("/home/O'Neil/share"), installDir = File("/home/O'Neil"), version = "1.0.7")
        assertEquals("powershell", cmd.first())
        val s = script(cmd)
        assertContains(s, "Add-AppxPackage -Path '" + File("/home/O''Neil/share", "Mjolnir.msix").path + "' -ExternalLocation '" + File("/home/O''Neil").path + "'")
        assertContains(s, "'1.0.7.0'")
        assertContains(s, "-Verb RunAs")
    }

    @Test fun neverAsksForAnAdministratorAtStart() {
        assertFalse("RunAs" in script(shareMenuCommand(true, mayAsk = false, dir = File("d"), installDir = File("i"), version = "1.0.7")))
    }

    // Test-Path Cert:\\… quietly says no when PowerShell can't load its certificate module (PowerShell 7's module path inherited).
    @Test fun looksForTheCertificateWithoutThePowerShellDrive() {
        val s = script(shareMenuCommand(true, mayAsk = false, dir = File("d"), installDir = File("i"), version = "1.0.7"))
        assertFalse("Cert:" in s); assertContains(s, "X509Store")
    }

    @Test fun removesThePackage() {
        val s = script(shareMenuCommand(false, mayAsk = true, dir = File("d"), installDir = File("i"), version = "1.0.7"))
        assertContains(s, "Remove-AppxPackage"); assertFalse("RunAs" in s)
    }

    @Test fun exitCodesBecomeResults(@TempDir dir: File) {
        fun set(code: Int) = setShareMenu(true, true, dir, "/opt/Mjolnir/Mjolnir.exe", exec = { code })
        assertEquals(ShareMenuResult.OK, set(0)); assertEquals(ShareMenuResult.DECLINED, set(3)); assertEquals(ShareMenuResult.FAILED, set(1))
        assertEquals(ShareMenuResult.FAILED, setShareMenu(true, true, null, "x", exec = { fail("nothing to run") }))
        assertEquals(ShareMenuResult.FAILED, setShareMenu(true, true, dir, null, exec = { fail("nothing to run") }))
    }
}
