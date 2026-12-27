[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$signing = Join-Path $root 'release-signing'
$keystore = Join-Path $signing 'netbyapp-release.p12'
$passwordFile = Join-Path $signing 'password.dpapi'
if (!(Test-Path $keystore) -or !(Test-Path $passwordFile)) {
    throw 'Signing files are missing. Run Initialize-ReleaseSigning.ps1 first.'
}
$secure = ConvertTo-SecureString ((Get-Content -LiteralPath $passwordFile -Raw).Trim())
$pointer = [IntPtr]::Zero
$previous = $env:NETBYAPP_SIGNING_PASSWORD
$output = Join-Path $root 'artifacts\android-arm64'
try {
    $pointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
    $env:NETBYAPP_SIGNING_PASSWORD = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($pointer)
    Push-Location $root
    & .\gradlew.bat :app:assembleRelease --no-daemon
    Pop-Location
    if ($LASTEXITCODE -ne 0) { throw 'Gradle assembleRelease failed.' }

    $apk = Join-Path $root 'app\build\outputs\apk\release\app-release.apk'
    if (!(Test-Path $apk)) { throw "Expected signed APK is missing at $apk." }
    New-Item -ItemType Directory -Path $output -Force | Out-Null
    $destination = Join-Path $output 'NetByApp-Signed.apk'
    Copy-Item -LiteralPath $apk -Destination $destination -Force
    $hash = (Get-FileHash $destination -Algorithm SHA256).Hash
    "$hash  NetByApp-Signed.apk" | Set-Content (Join-Path $output 'NetByApp-Signed.apk.sha256') -Encoding ASCII
    $sizeKb = [Math]::Round((Get-Item $destination).Length / 1024.0, 1)
    Write-Output "Sideload APK: $destination ($sizeKb KB)"
    Write-Output "SHA256: $hash"
} finally {
    $env:NETBYAPP_SIGNING_PASSWORD = $previous
    if ($pointer -ne [IntPtr]::Zero) { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($pointer) }
    $secure.Dispose()
}
