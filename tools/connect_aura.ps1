# Aura とこの PC のペア設定をやり直し、最新のアプリを入れる。「Aura をつなぐ.cmd」から呼ばれる
$adb  = 'C:\MyProj\musePapper\.tools\android-sdk-xr\platform-tools\adb.exe'
$apk  = 'C:\MyProj\SmartAuraIME\build\SmartAuraIME.apk'
$serial = 'adb-V3L66AH11861A4'   # この Aura だけを相手にする
$ime  = 'dev.smartaura.ime/.AuraInputService'

function Get-AuraDevice {
    foreach ($l in (& $adb devices)) {
        if ($l -match "^($serial.*?)\tdevice\s*$") { return $Matches[1] }
    }
}
function Wait-AuraDevice($sec) {
    $end = (Get-Date).AddSeconds($sec)
    while ((Get-Date) -lt $end) {
        $d = Get-AuraDevice
        if ($d) { return $d }
        Start-Sleep -Seconds 1
    }
}
function Test-Port($addr) {
    $h, $p = $addr -split ':'
    $c = New-Object Net.Sockets.TcpClient
    try { return ($c.ConnectAsync($h, [int]$p).Wait(1000) -and $c.Connected) } catch { return $false } finally { $c.Close() }
}
function Get-PairAddress {
    # 閉じた画面の古いアドレスが残っていることがあるので、いま本当に開いているものだけを選ぶ
    foreach ($l in (& $adb mdns services)) {
        if ($l -match "^$serial.*_adb-tls-pairing\._tcp\S*\s+(\d+\.\d+\.\d+\.\d+:\d+)") {
            $a = $Matches[1]
            if (Test-Port $a) { return $a }
        }
    }
}

Write-Host ''
Write-Host '=== Aura をつなぐ ===' -ForegroundColor Cyan
& $adb start-server | Out-Null
$dev = Wait-AuraDevice 4

if (-not $dev) {
    Write-Host ''
    Write-Host 'Aura で次の画面を開いて、そのままにしてください。'
    Write-Host '  開発者向けオプション → ワイヤレスデバッグ → ペア設定コードによるデバイスのペア設定' -ForegroundColor Yellow
    Write-Host ''
    Write-Host 'Aura を待っています（最大5分）...'
    $addr = $null
    $end = (Get-Date).AddMinutes(5)
    while (-not $addr -and (Get-Date) -lt $end) { $addr = Get-PairAddress; if (-not $addr) { Start-Sleep -Seconds 1 } }
    if (-not $addr) {
        Write-Host '自動では見つかりませんでした。' -ForegroundColor Yellow
        $addr = (Read-Host 'Aura の画面に出ているアドレス（例 192.168.11.5:12345）').Trim()
        if ($addr -notmatch '^\d+\.\d+\.\d+\.\d+:\d+$') { Write-Host 'アドレスの形が違います。もう一度やり直してください。' -ForegroundColor Red; return }
    } else { Write-Host '見つかりました。' -ForegroundColor Green }
    Write-Host ''
    # 番号は adb 自身が聞く（このスクリプトは番号を受け取らず、保存もしない）
    Write-Host 'Aura に出ている6桁の番号を入れて Enter を押してください。' -ForegroundColor Yellow
    & $adb pair $addr
    if ($LASTEXITCODE -ne 0) { Write-Host 'ペア設定できませんでした。もう一度ダブルクリックしてやり直してください。' -ForegroundColor Red; return }
    Write-Host ''
    Write-Host 'つながるのを待っています...'
    $dev = Wait-AuraDevice 6
    if (-not $dev) {
        # 自動でつながらない時は、いま開いている接続用の窓口へ直接つなぐ
        foreach ($l in (& $adb mdns services)) {
            if ($l -match "^$serial.*_adb-tls-connect\._tcp\S*\s+(\d+\.\d+\.\d+\.\d+:\d+)") {
                $a = $Matches[1]
                if (Test-Port $a) {
                    & $adb connect $a | Out-Null
                    foreach ($d in (& $adb devices)) { if ($d -match "^$([regex]::Escape($a))\tdevice") { $dev = $a } }
                    if ($dev) { break }
                }
            }
        }
    }
    if (-not $dev) { $dev = Wait-AuraDevice 15 }
    if (-not $dev) { Write-Host 'ペア設定はできましたが、接続がまだです。Claude に「ペアした」と伝えてください。' -ForegroundColor Yellow; return }
}

Write-Host 'つながりました。アプリを更新します...' -ForegroundColor Green
& $adb -s $dev install -r $apk
if ($LASTEXITCODE -ne 0) { Write-Host '更新に失敗しました。Claude に伝えてください。' -ForegroundColor Red; return }
& $adb -s $dev shell ime set $ime
Write-Host ''
Write-Host '完了です。スマホのページを再読み込みしてください。' -ForegroundColor Green
