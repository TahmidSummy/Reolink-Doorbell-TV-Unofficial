# Stress test of the Front Door app on a rooted TV emulator (emulator-5580) that has already been set up
# with a doorbell. Usage: pwsh -File stress_emulator.ps1
$adb='adb'; $e='emulator-5580'; $pkg='uk.family.doorbell'
function A { & $adb -s $e @args 2>&1 }
function Log($m) { "{0:HH:mm:ss} {1}" -f (Get-Date), $m }
function Pid_ { (A shell pidof $pkg | Out-String).Trim() }
function Mem { $o = A shell dumpsys meminfo $pkg | Out-String; $p = [regex]::Match($o,'TOTAL\s+(\d+)').Groups[1].Value; $id = Pid_; $t = (A shell "ls /proc/$id/task | wc -l" | Out-String).Trim(); $fd = (A shell "ls /proc/$id/fd | wc -l" | Out-String).Trim(); "PSS=${p}kB threads=$t fds=$fd" }
function Top { ((A shell "dumpsys activity activities | grep -m1 mResumedActivity") | Out-String).Trim() }
function Count($pat) { @(A logcat -d -s DOORBELL:V | Select-String $pat).Count }
function WaitLog($pat, $sec) { $end=(Get-Date).AddSeconds($sec); while((Get-Date) -lt $end){ if ((Count $pat) -gt 0) { return $true }; Start-Sleep -Milliseconds 500 }; return $false }

$end=(Get-Date).AddSeconds(200); do { Start-Sleep 4; $b = (A shell getprop sys.boot_completed | Out-String) } until ($b -match '1' -or (Get-Date) -gt $end)
A root | Out-Null; Start-Sleep 3
A install -r "$PSScriptRoot\..\app\build\outputs\apk\release\app-release.apk" | Select-Object -Last 1
A shell pm grant $pkg android.permission.RECORD_AUDIO | Out-Null
Start-Sleep 20   # let the network settle after boot
A logcat -c | Out-Null; A shell am start -n $pkg/.MainActivity | Out-Null
Log ("first open: picture=" + (WaitLog 'first picture' 20) + " subscribed=" + (WaitLog 'ONVIF subscribed' 20)); Log ("baseline " + (Mem))

Log "=== A: 30 simulated rings from the home screen ==="
$ok=0; $times=@()
1..30 | ForEach-Object {
  A shell input keyevent KEYCODE_BACK | Out-Null; A shell am start -a android.intent.action.MAIN -c android.intent.category.HOME | Out-Null; Start-Sleep -Milliseconds 1500
  A logcat -c | Out-Null; $t0=Get-Date
  A shell am startservice -n $pkg/.DoorbellService -a uk.family.doorbell.TEST_RING | Out-Null
  $shown=$false; $e2=(Get-Date).AddSeconds(12); while((Get-Date) -lt $e2){ if ((Top) -match 'uk.family.doorbell/.MainActivity' -and (Count 'first picture') -gt 0) { $shown=$true; break }; Start-Sleep -Milliseconds 300 }
  if ($shown) { $ok++; $times += ((Get-Date)-$t0).TotalSeconds }
}
Log ("rings that opened the screen with a picture: $ok / 30; seconds to picture avg {0:N1} max {1:N1}" -f (($times | Measure-Object -Average).Average), (($times | Measure-Object -Maximum).Maximum)); Log ("after A " + (Mem))

Log "=== B: 40 open/close cycles (leak check) ==="
$ok=0
1..40 | ForEach-Object { A logcat -c | Out-Null; A shell am start -n $pkg/.MainActivity | Out-Null; if (WaitLog 'first picture' 10) { $ok++ }; A shell input keyevent KEYCODE_BACK | Out-Null; Start-Sleep -Milliseconds 700 }
Log "opens that showed a picture: $ok / 40"; Log ("after B " + (Mem))

Log "=== C: 20 rapid talk presses, then a mix ==="
A shell am start -n $pkg/.MainActivity | Out-Null; Start-Sleep 3; A logcat -c | Out-Null
1..20 | ForEach-Object { A shell input keyevent --longpress KEYCODE_DPAD_CENTER | Out-Null; Start-Sleep -Milliseconds (Get-Random -Minimum 100 -Maximum 900) }
Start-Sleep 6
Log ("talk failures logged: " + (Count 'talk failed') + "; app still on screen: " + ((Top) -match 'uk.family.doorbell')); Log ("after C " + (Mem))
A shell input keyevent KEYCODE_BACK | Out-Null

Log "=== D: kill the app process 3 times; listener must come back ==="
1..3 | ForEach-Object { $p = Pid_; A logcat -c | Out-Null; $t0=Get-Date; A shell kill -9 $p | Out-Null; $back = WaitLog 'listener started' 90; Log ("kill $_ : listener back=$back after {0:N0}s, subscribed=" -f ((Get-Date)-$t0).TotalSeconds + (WaitLog 'ONVIF subscribed' 20)) }

Log "=== E: network off for 45 s, then on ==="
A logcat -c | Out-Null; A shell "svc wifi disable; svc data disable" | Out-Null; Start-Sleep 45
Log ("errors while offline: " + (Count 'listener error') + ", process alive: " + ((Pid_) -ne ''))
A logcat -c | Out-Null; A shell "svc wifi enable; svc data enable" | Out-Null; $t0=Get-Date
Log ("resubscribed after network returned: " + (WaitLog 'ONVIF subscribed' 90) + (" ({0:N0}s)" -f ((Get-Date)-$t0).TotalSeconds))
A logcat -c | Out-Null; A shell am startservice -n $pkg/.DoorbellService -a uk.family.doorbell.TEST_RING | Out-Null
Log ("ring after recovery shows picture: " + (WaitLog 'first picture' 15)); A shell input keyevent KEYCODE_BACK | Out-Null

Log "=== F: reboot; listener must start by itself ==="
A reboot | Out-Null; Start-Sleep 20
$end=(Get-Date).AddSeconds(240); do { Start-Sleep 4; $b = (A shell getprop sys.boot_completed | Out-String) } until ($b -match '1' -or (Get-Date) -gt $end)
Log ("booted=$($b.Trim()); listener started by itself: " + (WaitLog 'listener started' 90) + "; subscribed: " + (WaitLog 'ONVIF subscribed' 60))
Log ("crashes in log (FATAL for our app): " + @(A logcat -d | Select-String 'FATAL EXCEPTION' -Context 0,3 | Where-Object { $_.Context.PostContext -match 'uk.family.doorbell' }).Count)
Log "=== done ==="
