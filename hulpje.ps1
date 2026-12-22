# Start het hulpje van de autodialer op elke gekoppelde gsm waar het niet meer draait.
# Bedoeld om te dubbelklikken via een snelkoppeling, na een herstart van de gsm.
#   -Stil   niet wachten op Enter
param([switch]$Stil)

$adb = Join-Path $HOME 'platform-tools\adb.exe'
$app = 'be.dhaeyer.autodialer'
$liepAl = [bool](Get-Process adb -ErrorAction SilentlyContinue)

$start = 'export CLASSPATH=$(pm path be.dhaeyer.autodialer | head -n 1 | cut -d: -f2); ' +
    'setsid nohup app_process / --nice-name=autodialer_hulpje be.dhaeyer.autodialer.Injector ' +
    '>/data/local/tmp/autodialer_hulpje.log 2>&1 </dev/null & sleep 3; pgrep -f ^autodialer_hulpje'

function Get-Gsm {
    & $adb devices | Select-String '^(\S+)\s+device$' | ForEach-Object { $_.Matches[0].Groups[1].Value }
}

Write-Host 'Ik zoek je gsm...'
& $adb start-server 2>$null
# Het adres verandert telkens; de gsm maakt het zelf bekend op de wifi.
foreach ($poging in 1..5) {
    Start-Sleep -Seconds 2
    $adressen = @(& $adb mdns services | Select-String '_adb-tls-connect\S*\s+(\S+:\d+)' |
        ForEach-Object { $_.Matches[0].Groups[1].Value } | Select-Object -Unique)
    foreach ($adres in $adressen) { & $adb connect $adres | Out-Null }
    if ($adressen -and (Get-Gsm)) { break }
}

$gezien = @()
foreach ($gsm in @(Get-Gsm)) {
    # Dezelfde gsm kan er twee keer staan: op adres en op naam.
    $nummer = "$(& $adb -s $gsm shell getprop ro.serialno)".Trim()
    if ($gezien -contains $nummer) { continue }
    $gezien += $nummer
    $naam = "$(& $adb -s $gsm shell settings get global device_name)".Trim()

    if (-not (& $adb -s $gsm shell pm path $app)) {
        Write-Host "$naam : de autodialer staat er niet op." -ForegroundColor Yellow
    } elseif (& $adb -s $gsm shell 'pgrep -f ^autodialer_hulpje') {
        Write-Host "$naam : het hulpje draait al." -ForegroundColor Green
    } elseif (& $adb -s $gsm shell $start) {
        Write-Host "$naam : het hulpje is gestart." -ForegroundColor Green
    } else {
        Write-Host "$naam : het hulpje start niet." -ForegroundColor Red
        & $adb -s $gsm shell 'tail -n 5 /data/local/tmp/autodialer_hulpje.log'
    }
}

if (-not $gezien) {
    Write-Host 'Geen gsm gevonden.' -ForegroundColor Red
    Write-Host 'Zet op de gsm "Draadloze foutopsporing" aan (bij Ontwikkelaarsopties),'
    Write-Host 'op dezelfde wifi als deze pc. Dubbelklik dan opnieuw.'
}
if (-not $liepAl) { & $adb kill-server }
if (-not $Stil) { Read-Host 'Druk op Enter om te sluiten' | Out-Null }
