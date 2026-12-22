# Bouwt de Autodialer voor Android.
#
#   .\bouw.ps1               testen en de APK bouwen
#   .\bouw.ps1 -Installeer   daarna op de verbonden gsm zetten (adb) en het recht geven
#                            om te zien wanneer er opgenomen wordt
#
# Nodig: Rust met target aarch64-linux-android, JDK 17, de Android-SDK met NDK, adb.

param([switch]$Installeer)

$ErrorActionPreference = 'Stop'
$app = 'be.dhaeyer.autodialer'
$sdk = Join-Path $HOME 'Android\Sdk'
$ndk = (Get-ChildItem "$sdk\ndk" | Sort-Object { [version]$_.Name } | Select-Object -Last 1).FullName
$jdk = (Get-ChildItem 'C:\Program Files\Eclipse Adoptium' -Filter 'jdk-17*' | Sort-Object Name | Select-Object -Last 1).FullName
$doel = 'aarch64-linux-android'

$env:ANDROID_HOME = $sdk
$env:JAVA_HOME = $jdk
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER =
    "$ndk\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android31-clang.cmd"
$env:AUTODIALER_HOST_LIB = "$PSScriptRoot\target\debug"

function Invoke-Step([string]$Naam, [scriptblock]$Stap) {
    Write-Host "== $Naam"
    & $Stap
    if ($LASTEXITCODE -ne 0) { throw "$Naam is mislukt." }
}

if (-not (Test-Path "$PSScriptRoot\android\app\src\main\assets\bericht.mp3")) {
    throw 'Zet eerst de opname in android\app\src\main\assets\bericht.mp3.'
}

Push-Location $PSScriptRoot
try {
    Invoke-Step 'Rust testen' { cargo test --quiet }
    Invoke-Step 'Rust voor de tests op de pc' { cargo build --quiet --lib }
    Invoke-Step 'Rust voor de gsm' { cargo build --quiet --release --lib --target $doel }
    $lib = 'android\app\src\main\jniLibs\arm64-v8a'
    New-Item -ItemType Directory -Force $lib | Out-Null
    Copy-Item "target\$doel\release\libautodialer.so" $lib

    Set-Location android
    Invoke-Step 'App testen en bouwen' { .\gradlew.bat --console=plain -q :app:testDebugUnitTest :app:assembleDebug }
} finally {
    Pop-Location
}

$apk = "$PSScriptRoot\android\app\build\outputs\apk\debug\app-debug.apk"
Write-Host "APK: $apk"

if ($Installeer) {
    $adb = Join-Path $HOME 'platform-tools\adb.exe'
    Invoke-Step 'Op de gsm zetten' { & $adb install -r $apk }
    Invoke-Step 'Opnemen laten zien' { & $adb shell appops set $app MANAGE_ONGOING_CALLS allow }
    Invoke-Step 'App openen' { & $adb shell am start -n "$app/.MainActivity" }
}
