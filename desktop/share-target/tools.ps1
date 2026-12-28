# Shared by build.ps1 and the test: finding and running the SDK tools and the C++ compiler.
function Invoke-Tool([string] $exe) {
    & $exe @args | Out-Host
    if ($LASTEXITCODE -ne 0) { throw "$(Split-Path -Leaf $exe) failed ($LASTEXITCODE)" }
}

function Find-SdkTool([string] $name) {
    $found = Get-ChildItem "${env:ProgramFiles(x86)}\Windows Kits\10\bin\10.*\x64\$name" | Sort-Object { [version] $_.Directory.Parent.Name } | Select-Object -Last 1
    if (-not $found) { throw "$name not found: install the Windows SDK" }
    $found.FullName
}

# Compiles one C++ file to a program that needs no runtime installed.
function Invoke-Cl([string] $source, [string] $exe, [string] $manifest = '') {
    $vs = & "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe" -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    if (-not $vs) { throw 'Visual Studio C++ tools not found' }
    $obj = Join-Path ([IO.Path]::GetTempPath()) "mjolnir-obj-$PID-$([IO.Path]::GetFileNameWithoutExtension($source)).obj"
    $embed = if ($manifest) { "/MANIFEST:EMBED `"/MANIFESTINPUT:$manifest`"" } else { '' }
    $bat = "$obj.cmd"
    @"
@call "$vs\VC\Auxiliary\Build\vcvars64.bat" >nul || exit /b 1
@cl /nologo /std:c++20 /EHsc /O1 /MT /W4 /DUNICODE /D_UNICODE "/Fo$obj" "/Fe$exe" "$source" /link /SUBSYSTEM:WINDOWS $embed WindowsApp.lib user32.lib ole32.lib oleaut32.lib uiautomationcore.lib shell32.lib
"@ | Set-Content -Encoding ascii $bat
    Invoke-Tool $env:ComSpec /c $bat
    Remove-Item $obj, $bat
}
