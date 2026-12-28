package app.mjolnir.desktop

import java.io.File
import java.util.Base64

enum class ShareMenuResult { OK, /** The administrator prompt was refused, or was needed and not allowed. */ DECLINED, FAILED }

const val SHARE_MENU_DECLINED = "Windows needs an administrator's OK to show Mjolnir in the Share menu. Tick the box again and choose Yes."
const val SHARE_MENU_FAILED = "Couldn't change the Windows Share menu."
private const val EXIT_DECLINED = 3
private const val PACKAGE = "Mjolnir.Share" // Identity Name in desktop/share-target/AppxManifest.xml

/**
 * The folder with the signed package that puts Mjolnir in the Windows Share panel, its certificate and the helper program
 * (built by desktop/share-target/build.ps1); null when this build doesn't carry them, or outside an installed app.
 */
fun shareMenuDir(resourcesDir: String? = System.getProperty("compose.application.resources.dir")): File? =
    resourcesDir?.let { File(it, "share") }?.takeIf { File(it, "Mjolnir.msix").isFile && File(it, "Mjolnir.cer").isFile }

/**
 * PowerShell that registers or removes the package for this user. Windows accepts it only once the PC trusts its
 * certificate, which takes an administrator's OK, one time; without [mayAsk] it gives up instead of asking.
 */
internal fun shareMenuCommand(enabled: Boolean, mayAsk: Boolean, dir: File, installDir: File, version: String): List<String> {
    fun quoted(f: File) = "'${psQuote(f.path)}'"
    val remove = "Get-AppxPackage -Name '$PACKAGE' | Remove-AppxPackage"
    val trust = if (mayAsk) {
        """
        try { ${'$'}p = Start-Process certutil.exe -Verb RunAs -WindowStyle Hidden -Wait -PassThru -ArgumentList ('-f -addstore TrustedPeople "' + ${'$'}cer + '"') } catch { exit $EXIT_DECLINED }
        if (${'$'}p.ExitCode -ne 0) { exit 1 }
        """.trimIndent()
    } else {
        "exit $EXIT_DECLINED"
    }
    val body = if (!enabled) remove else """
        |${'$'}cer = ${quoted(File(dir, "Mjolnir.cer"))}
        |${'$'}id = (New-Object System.Security.Cryptography.X509Certificates.X509Certificate2 ${'$'}cer).Thumbprint
        |${'$'}store = New-Object System.Security.Cryptography.X509Certificates.X509Store 'TrustedPeople', 'LocalMachine'
        |${'$'}store.Open('ReadOnly')
        |if (-not ${'$'}store.Certificates.Find('FindByThumbprint', ${'$'}id, ${'$'}false).Count) {
        |${trust}
        |}
        |${if (mayAsk) remove else ""}
        |${'$'}have = Get-AppxPackage -Name '$PACKAGE'
        |if (-not ${'$'}have -or ${'$'}have.Version -ne '$version.0') {
        |Add-AppxPackage -Path ${quoted(File(dir, "Mjolnir.msix"))} -ExternalLocation ${quoted(installDir)} -ForceUpdateFromAnyVersion
        |}
    """.trimMargin()
    val script = "${'$'}ErrorActionPreference = 'Stop'\n${'$'}ProgressPreference = 'SilentlyContinue'\ntry {\n$body\nexit 0\n} catch { Write-Output ${'$'}_; exit 1 }"
    return listOf("powershell", "-NoProfile", "-NonInteractive", "-EncodedCommand", Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE)))
}

/** Shows Mjolnir in the Windows Share panel, or takes it out. [mayAsk]: the user is at the screen, so Windows may ask for an administrator. */
fun setShareMenu(
    enabled: Boolean,
    mayAsk: Boolean,
    dir: File? = shareMenuDir(),
    exePath: String? = System.getProperty("jpackage.app-path"),
    version: String = appVersion(),
    exec: (List<String>) -> Int = ::runProcess,
): ShareMenuResult {
    if (dir == null || exePath == null) return ShareMenuResult.FAILED
    return when (exec(shareMenuCommand(enabled, mayAsk, dir, File(exePath).absoluteFile.parentFile, version))) {
        0 -> ShareMenuResult.OK
        EXIT_DECLINED -> ShareMenuResult.DECLINED
        else -> ShareMenuResult.FAILED
    }
}
