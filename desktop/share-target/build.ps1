# Builds what puts Mjolnir in the Windows Share panel: the helper program and the signed identity package (see
# AppxManifest.xml). Needs Visual Studio's C++ tools and the Windows SDK.
param(
    [Parameter(Mandatory)] [string] $Version,      # 1.0.123
    [Parameter(Mandatory)] [string] $Pfx,          # the signing certificate, subject CN=Mjolnir
    [Parameter(Mandatory)] [string] $PfxPassword,
    [Parameter(Mandatory)] [string] $Out           # receives the files of <install folder>\app\resources\share
)
$ErrorActionPreference = 'Stop'
$here = $PSScriptRoot
. "$here\tools.ps1"

$work = Join-Path ([IO.Path]::GetTempPath()) "mjolnir-share-$PID"
New-Item -ItemType Directory -Force $Out, "$work\pkg\app\resources\share" | Out-Null

Invoke-Cl "$here\MjolnirShare.cpp" "$Out\MjolnirShare.exe" "$here\MjolnirShare.exe.manifest"
Copy-Item "$here\assets\*.png" $Out
Copy-Item "$here\assets\*.png" "$work\pkg\app\resources\share"
(Get-Content -Raw "$here\AppxManifest.xml").Replace('@VERSION@', "$Version.0") | Set-Content -Encoding utf8 "$work\pkg\AppxManifest.xml"
Invoke-Tool (Find-SdkTool makeappx.exe) pack /o /nv /d "$work\pkg" /p "$Out\Mjolnir.msix"
Invoke-Tool (Find-SdkTool signtool.exe) sign /fd SHA256 /a /f $Pfx /p $PfxPassword "$Out\Mjolnir.msix"
# The public half, which the app asks Windows to trust.
$cert = [Security.Cryptography.X509Certificates.X509Certificate2]::new($Pfx, $PfxPassword)
if ($cert.Subject -ne 'CN=Mjolnir') { throw "The signing certificate's subject must be CN=Mjolnir, not $($cert.Subject)" }
[IO.File]::WriteAllBytes("$Out\Mjolnir.cer", $cert.Export('Cert'))
Remove-Item -Recurse -Force $work
