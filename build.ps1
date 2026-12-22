# Smart Aura IME をビルドする。出力: build\SmartAuraIME.apk
# この PC にある道具を使う：Unity 6000.6.7f1 付属の OpenJDK 17、musePapper\.tools\android-sdk-xr の SDK、~/.gradle の Gradle 9.3.1。
param([switch]$Install)
$ErrorActionPreference = 'Stop'
$U = 'C:\Program Files\Unity\Hub\Editor\6000.6.7f1\Editor\Data\PlaybackEngines\AndroidPlayer'
$sdk = 'C:\MyProj\musePapper\.tools\android-sdk-xr'
$env:JAVA_HOME = "$U\OpenJDK"
$gradle = Get-ChildItem "$env:USERPROFILE\.gradle\wrapper\dists\gradle-9.3.1-bin" -Recurse -Filter gradle.bat | Select-Object -First 1 -ExpandProperty FullName
$root = $PSScriptRoot
Set-Content -Encoding ascii "$root\local.properties" ("sdk.dir=" + ($sdk -replace '\\', '/'))
cmd /c "`"$gradle`" -p `"$root`" --no-daemon assembleDebug 2>&1" | Where-Object { $_ -notmatch 'Exception while marshalling' }
if ($LASTEXITCODE -ne 0) { throw 'ビルド失敗' }
New-Item -ItemType Directory -Force "$root\build" | Out-Null
Copy-Item "$root\app\build\outputs\apk\debug\app-debug.apk" "$root\build\SmartAuraIME.apk" -Force
Get-Item "$root\build\SmartAuraIME.apk" | Select-Object FullName, Length
if ($Install) { & "$sdk\platform-tools\adb.exe" install -r "$root\build\SmartAuraIME.apk" }
