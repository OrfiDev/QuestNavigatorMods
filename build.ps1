param(
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$AndroidSdk = $env:ANDROID_HOME,
    [switch]$RestartLauncher
)

$ErrorActionPreference = 'Stop'
if ($JavaHome) { $env:JAVA_HOME = $JavaHome }
if (!$AndroidSdk) { $AndroidSdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
$env:ANDROID_HOME = $AndroidSdk

$buildTools = Get-ChildItem (Join-Path $AndroidSdk 'build-tools') -Directory |
    Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' } |
    Sort-Object { [version]$_.Name } -Descending |
    Select-Object -First 1
$apksigner = Join-Path $buildTools.FullName 'apksigner.bat'
if (!(Test-Path $apksigner)) { throw 'Install Android SDK Build-Tools first.' }

$propertiesPath = Join-Path $PSScriptRoot 'gradle.properties'
$properties = Get-Content $propertiesPath -Raw
$versionMatch = [regex]::Match($properties, '(?m)^moduleVersionCode=(\d+)\r?$')
if (!$versionMatch.Success) { throw 'Missing moduleVersionCode in gradle.properties.' }
$nextVersion = [int]$versionMatch.Groups[1].Value + 1

Push-Location $PSScriptRoot
try {
    # assembleDebug automatically signs with the persistent Android debug key.
    & .\gradlew.bat :app:assembleDebug "-PmoduleVersionCode=$nextVersion"
    if ($LASTEXITCODE -ne 0) { throw 'Build failed; version was not incremented.' }

    $apk = Join-Path $PSScriptRoot 'build\app\outputs\apk\debug\app-debug.apk'
    & $apksigner verify --verbose --print-certs $apk
    if ($LASTEXITCODE -ne 0) { throw 'Signature verification failed; version was not incremented.' }

    $builds = Join-Path $PSScriptRoot 'builds'
    New-Item -ItemType Directory -Path $builds -Force > $null
    $output = Join-Path $builds "QuestNavigatorMods-1.0.$nextVersion.apk"
    Copy-Item -LiteralPath $apk -Destination $output
    $properties = $properties -replace '(?m)^moduleVersionCode=\d+', "moduleVersionCode=$nextVersion"
    Set-Content -LiteralPath $propertiesPath -Value $properties -NoNewline -Encoding UTF8
    Write-Host "Built and debug-signed: $output"

    try {
        $adb = Join-Path $AndroidSdk 'platform-tools\adb.exe'
        # A headset on USB and the same one over Wi-Fi are two devices to adb, and it refuses both.
        $devices = @(& $adb devices | Select-String '\tdevice$' | ForEach-Object { ($_ -split '\t')[0] })
        if (!$devices) { throw 'No device is connected and authorized.' }
        if ($devices.Count -gt 1) { Write-Host "Installing to $($devices[0]) of $($devices.Count) devices." }
        & $adb -s $devices[0] install -r $output
        if ($LASTEXITCODE -ne 0) { throw 'ADB install failed. Check the device connection and authorization.' }
    } catch {
        Write-Warning "APK saved, but automatic installation failed: $_"
        return
    }

    if (!$RestartLauncher) {
        Write-Host 'Installed. Use Kill launcher in settings, or -RestartLauncher, to load the new code.'
        return
    }

    try {
        & $adb -s $devices[0] shell am force-stop com.oculus.panelapp.library
        if ($LASTEXITCODE -ne 0) { throw 'ADB force-stop failed.' }
        Write-Host 'Installed and stopped Quest Library. Reopen it to load the updated module.'
    } catch {
        Write-Warning "Installed, but could not stop Quest Library: $_"
    }
} finally {
    Pop-Location
}
