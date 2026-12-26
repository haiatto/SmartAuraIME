# Smart Aura IME をビルドする。出力: build\SmartAuraIME.apk
# この PC にある道具を使う：Unity 6000.6.7f1 付属の OpenJDK 17、musePapper\.tools\android-sdk-xr の SDK、~/.gradle の Gradle 9.3.1。
# -Release: 公開用（~/.smartaura/release.properties の鍵で署名）。出力: build\SmartAuraIME-release.apk
param([switch]$Install, [switch]$Release)
$ErrorActionPreference = 'Stop'
$U = 'C:\Program Files\Unity\Hub\Editor\6000.6.7f1\Editor\Data\PlaybackEngines\AndroidPlayer'
$sdk = 'C:\MyProj\musePapper\.tools\android-sdk-xr'
$env:JAVA_HOME = "$U\OpenJDK"
$gradle = Get-ChildItem "$env:USERPROFILE\.gradle\wrapper\dists\gradle-9.3.1-bin" -Recurse -Filter gradle.bat | Select-Object -First 1 -ExpandProperty FullName
$root = $PSScriptRoot
Set-Content -Encoding ascii "$root\local.properties" ("sdk.dir=" + ($sdk -replace '\\', '/'))
$task = if ($Release) { 'assembleRelease' } else { 'assembleDebug' }
if ($Release -and -not (Test-Path "$env:USERPROFILE\.smartaura\release.properties") -and -not $env:SMARTAURA_SIGNING) { throw '公開用の鍵がありません（~/.smartaura/release.properties）' }
cmd /c "`"$gradle`" -p `"$root`" --no-daemon $task 2>&1" | Where-Object { $_ -notmatch 'Exception while marshalling' }
if ($LASTEXITCODE -ne 0) { throw 'ビルド失敗' }
New-Item -ItemType Directory -Force "$root\build" | Out-Null
$src = if ($Release) { "$root\app\build\outputs\apk\release\app-release.apk" } else { "$root\app\build\outputs\apk\debug\app-debug.apk" }
$out = if ($Release) { "$root\build\SmartAuraIME-release.apk" } else { "$root\build\SmartAuraIME.apk" }
Copy-Item $src $out -Force
Get-Item $out | Select-Object FullName, Length
if ($Install) { & "$sdk\platform-tools\adb.exe" install -r $out }
