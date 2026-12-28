# Tries the Windows Share panel for real on a CI runner (windows-11-arm, the only one with Windows 11): builds the app
# folder the MSI installs, turns the entry on with the app's own code, shares a link and a file from another program,
# picks Mjolnir in the panel, then turns the entry off. Mjolnir.exe is replaced by one that records its arguments.
# Changes the machine (trusts a throwaway certificate, clears the desktop): not for a PC you use.
param([switch] $NoPanel) # only on and off: Windows Server's panel lists no apps
$ErrorActionPreference = 'Stop'
$here = $PSScriptRoot; $root = (Resolve-Path "$here\..\..\..").Path; $tmp = $env:RUNNER_TEMP
. "$here\..\tools.ps1"
Add-Type -AssemblyName System.Windows.Forms, System.Drawing

function Save-Screen([string] $name) {
    $b = [Windows.Forms.Screen]::PrimaryScreen.Bounds
    $bmp = [Drawing.Bitmap]::new($b.Width, $b.Height)
    [Drawing.Graphics]::FromImage($bmp).CopyFromScreen(0, 0, 0, 0, $bmp.Size)
    $bmp.Save("$tmp\share-$name.png")
}

function Set-ShareMenu([string] $on) {
    $env:MJOLNIR_SHARE_TEST_APP = $app; $env:MJOLNIR_SHARE_TEST_ON = $on
    Remove-Item "$tmp\share-menu.log" -ErrorAction Ignore
    # --no-daemon: on ARM, a running Gradle daemon doesn't take over these variables and the test would be skipped.
    try { Invoke-Tool "$root\gradlew.bat" --no-daemon -p $root :desktop:test --tests '*ShareMenuWindowsTest*' --rerun }
    finally { "PowerShell said: $(Get-Content -Raw "$tmp\share-menu.log" -ErrorAction Ignore)" | Out-Host }
    if (-not (Test-Path "$tmp\share-menu.log")) { throw 'The test did not run' }
}

# Windows PowerShell, as the app uses: PowerShell 7 can't be relied on to list packages.
function Get-Registered { "$(powershell -NoProfile -NonInteractive -Command '(Get-AppxPackage -Name Mjolnir.Share).Version')".Trim() }

# Shares [what] (a link or a file's path) and checks what Mjolnir.exe was started with.
function Test-Share([string] $name, [string] $what) {
    Remove-Item "$app\Mjolnir.exe.args.txt", "$tmp\probe*.log" -ErrorAction Ignore
    # Not elevated, like a browser: Windows doesn't show the panel's apps to an elevated program.
    $action = New-ScheduledTaskAction -Execute "$tmp\ShareProbe.exe" -Argument "`"$what`"" -WorkingDirectory $tmp
    $user = New-ScheduledTaskPrincipal -UserId "$env:USERDOMAIN\$env:USERNAME" -LogonType Interactive -RunLevel Limited
    Register-ScheduledTask "share-$name" -Action $action -Principal $user -Force | Out-Null
    Start-ScheduledTask "share-$name"
    $shot = $false
    for ($i = 0; $i -lt 90 -and -not (Test-Path "$app\Mjolnir.exe.args.txt"); $i++) {
        Start-Sleep -Milliseconds 500
        if (-not $shot -and (Get-Content "$tmp\probe.log" -ErrorAction Ignore) -match 'found') { Save-Screen $name; $shot = $true }
    }
    if (-not $shot) { Save-Screen $name }
    Start-Sleep 1
    Get-Content "$tmp\probe*.log" -ErrorAction Ignore | Out-Host
    $got = Get-Content -Raw "$app\Mjolnir.exe.args.txt" -ErrorAction Ignore
    if ("$got".TrimEnd() -ne $what) { throw "$name`: Mjolnir was started with '$got', not '$what'" }
    "PASS $name`: $what" | Out-Host
    Get-Process ShareProbe -ErrorAction Ignore | Wait-Process -Timeout 20 -ErrorAction Ignore
}

$cert = New-SelfSignedCertificate -Type Custom -Subject 'CN=Mjolnir' -KeyUsage DigitalSignature -CertStoreLocation Cert:\CurrentUser\My -TextExtension @('2.5.29.37={text}1.3.6.1.5.5.7.3.3', '2.5.29.19={text}')
Export-PfxCertificate $cert -FilePath "$tmp\throwaway.pfx" -Password (ConvertTo-SecureString throwaway -AsPlainText -Force) | Out-Null
Remove-Item "Cert:\CurrentUser\My\$($cert.Thumbprint)"
& "$here\..\build.ps1" -Version 1.0.999 -Pfx "$tmp\throwaway.pfx" -PfxPassword throwaway -Out "$root\desktop\build\share-target\windows\share"

Invoke-Tool "$root\gradlew.bat" -p $root :desktop:createDistributable
$app = "$root\desktop\build\compose\binaries\main\app\Mjolnir"
foreach ($f in 'Mjolnir.exe', 'app\resources\share\MjolnirShare.exe', 'app\resources\share\Mjolnir.msix') { if (-not (Test-Path "$app\$f")) { throw "$f is not in the installed app" } }
Remove-Item -Force "$app\Mjolnir.exe"
Invoke-Cl "$here\FakeMjolnir.cpp" "$app\Mjolnir.exe"
Invoke-Cl "$here\ShareProbe.cpp" "$tmp\ShareProbe.exe"

Set-ShareMenu true
$version = Get-Registered
if ($version -ne '1.0.999.0') { throw "Not registered: '$version'" }
'PASS on'

if (-not $NoPanel) {
    # The runner's first-sign-in screen covers the desktop.
    Stop-Process -Force -ErrorAction Ignore -Name WWAHost
    Start-Sleep 5
    if (-not (Get-Process explorer -ErrorAction Ignore)) { Start-Process explorer; Start-Sleep 10 }
    Stop-Process -Force -ErrorAction Ignore -Name wsl, StartMenuExperienceHost
    (New-Object -ComObject Shell.Application).MinimizeAll(); Start-Sleep 3

    Test-Share link 'https://example.com/a?b=1&c=%22x%22'
    $file = "$tmp\a shared file.txt"; Set-Content $file 'hello'
    Test-Share file $file
}

Set-ShareMenu false
if (Get-Registered) { throw 'Still registered after turning it off' }
'PASS off'
