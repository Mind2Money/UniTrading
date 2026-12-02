# Run from an extracted source tree using PowerShell 7 on Windows x64.
# Build prerequisites are listed in docs/local-build.md.
# This build creates a local portable ZIP.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
if (!$IsWindows -or [System.Runtime.InteropServices.RuntimeInformation]::OSArchitecture -ne 'X64') {
    throw 'Windows x64 and PowerShell 7 are required.'
}
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
    & .\gradlew.bat :broker-api:desktopTest --tests '*TradeBubbleTapeTest' :rithmic-broker:desktopTest --tests '*RithmicOrderFlowTest' :composeApp:desktopTest --tests '*TradeBubbleOverlayTest' :composeApp:createDistributable
    if ($LASTEXITCODE -ne 0) { throw "Gradle failed with exit code $LASTEXITCODE." }
    $app = 'composeApp/build/compose/binaries/main/app/UniTrading'
    foreach ($path in @('UniTrading.exe', 'runtime/bin/server/jvm.dll', 'app/resources/tradovate-login/1.1.1/UniTrading.TradovateLogin.exe')) {
        if (!(Test-Path -LiteralPath (Join-Path $app $path) -PathType Leaf)) { throw "Missing $path" }
    }
    $version = (Get-Item "$app/UniTrading.exe").VersionInfo.ProductVersion
    if ($version -ne '1.8.5') { throw "Unexpected launcher version $version" }
    $dist = New-Item -ItemType Directory -Force dist
    $output = Join-Path $dist.FullName "UniTrading-$version-orderflow-windows-x64.zip"
    $temporary = Join-Path $dist.FullName ("orderflow-" + [guid]::NewGuid() + ".zip")
    try {
        Compress-Archive -Path $app -DestinationPath $temporary
        Move-Item -Force $temporary $output
    } finally {
        if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary }
    }
    Get-FileHash -Algorithm SHA256 $output | Format-List
} finally {
    Pop-Location
}
