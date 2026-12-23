# Installed-app acceptance for the windows-msi CI job (runner only).
#
# Why this exists (PR #11 independent acceptance, P0): the MSI built,
# signed, installed, upgraded and uninstalled green, but its bundled
# Java runtime was missing java.net.http, so the account system
# (created before the main window) would fail class loading on first
# launch. Install checks alone cannot catch that. This script proves,
# against the actually-installed payload:
#   1. the runtime image carries java.net.http;
#   2. jdeps module dependencies of every app jar are a subset of the
#      runtime image modules (audit: no other module silently absent);
#   3. account/Portal classes resolve under exactly the packaged
#      module set (CheckDesktopModules probe);
#   4. FlyLink.exe really launches, the FlinkVPN main window appears
#      and stays responsive, a second launch wakes it and exits
#      (single instance), and the app exits normally on window
#      close (minimize-to-tray pre-seeded off for the runner user).
#
# Never run this against a real user install: it launches the app and
# writes %USERPROFILE%\.flylink\settings.properties.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$AppRoot,
    [string]$Label = "installed"
)
$ErrorActionPreference = 'Stop'

$runtimeModulesFile = Join-Path $AppRoot 'runtime/lib/modules'
$appDir = Join-Path $AppRoot 'app'
$configPath = Join-Path $appDir 'FlyLink.cfg'
$appExe = Join-Path $AppRoot 'FlyLink.exe'
foreach ($p in @($runtimeModulesFile, $configPath, $appExe)) {
    if (-not (Test-Path -LiteralPath $p -PathType Leaf)) {
        throw "[$Label] required installed file absent: $p"
    }
}

$jdkBin = Split-Path -Parent (Get-Command javac.exe -CommandType Application -ErrorAction Stop).Source
$java = Join-Path $jdkBin 'java.exe'
$javac = Join-Path $jdkBin 'javac.exe'
$jimage = Join-Path $jdkBin 'jimage.exe'
$jdeps = Join-Path $jdkBin 'jdeps.exe'

# 1. Runtime module list from the installed image.
$modules = @(& $jimage list $runtimeModulesFile |
    Where-Object { $_ -match '^Module: ' } |
    ForEach-Object { ($_ -replace '^Module: ', '').Trim() })
if ($LASTEXITCODE -ne 0 -or -not $modules.Count) {
    throw "[$Label] cannot list runtime modules"
}
Write-Host "[$Label] runtime modules ($($modules.Count)): $($modules -join ',')"
if ('java.net.http' -notin $modules) {
    throw "[$Label] P0 REGRESSION: java.net.http missing from packaged runtime"
}
Write-Host "[$Label] MODULE-OK: java.net.http present"

# JVM memory caps must really be in the packaged launcher config
# (v0.1.17: Yi measured 839 MB GUI; v0.1.13 capped heap only and
# nobody asserted the .cfg). Missing cap = fail, not ship.
$cfgRaw = Get-Content -LiteralPath $configPath -Raw -Encoding UTF8
foreach ($opt in @('-Xms16m','-Xmx192m','-Xss512k','-XX:+UseSerialGC','-XX:MaxMetaspaceSize=96m','-XX:ReservedCodeCacheSize=64m','-XX:MaxDirectMemorySize=64m','-XX:TieredStopAtLevel=1','-Dskiko.gpu.resourceCacheLimit=33554432')) {
    if ($cfgRaw -notmatch [regex]::Escape($opt)) {
        throw "[$Label] FlyLink.cfg missing JVM memory cap: $opt"
    }
}
Write-Host "[$Label] CFG-MEMORY-OK: all JVM memory caps in installed FlyLink.cfg"

# App classpath from the jpackage launcher config.
$config = Get-Content -LiteralPath $configPath -Encoding UTF8
$cp = @(
    foreach ($row in $config) {
        if (-not $row.StartsWith('app.classpath=')) { continue }
        if ($row -notmatch '^app\.classpath=\$APPDIR[\\/]([A-Za-z0-9._+-]+\.jar)$') {
            throw "[$Label] unexpected classpath entry: $row"
        }
        $path = Join-Path $appDir $Matches[1]
        if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
            throw "[$Label] missing application JAR: $path"
        }
        (Get-Item -LiteralPath $path).FullName
    }
)
if (-not $cp.Count) { throw "[$Label] application classpath is empty" }
Write-Host "[$Label] classpath jars: $($cp.Count)"

# 2. jdeps audit: every JDK module the app jars statically depend on
#    must be in the runtime image. Optional/reflective-only modules
#    that jdeps still reports are listed explicitly with the reason;
#    anything else missing fails the job so it gets added to
#    nativeDistributions.modules instead of failing at user launch.
$optionalModules = @{
    # PKCS#11 / smartcard providers are only reached via JCA provider
    # lookup when such hardware is configured; the app never does.
    'jdk.crypto.cryptoki' = 'JCA PKCS#11 provider, never configured by the app'
    'java.smartcardio'    = 'smartcard API, unused by the app'
}
$jdepsOut = & $jdeps --ignore-missing-deps --multi-release 17 `
    --print-module-deps @cp 2>&1
if ($LASTEXITCODE -ne 0) {
    throw "[$Label] jdeps failed: $jdepsOut"
}
$required = @(($jdepsOut | Select-Object -Last 1) -split ',' |
    ForEach-Object { $_.Trim() } | Where-Object { $_ })
Write-Host "[$Label] jdeps required modules: $($required -join ',')"
$missing = @($required | Where-Object { $_ -notin $modules })
foreach ($m in $missing) {
    if ($optionalModules.ContainsKey($m)) {
        Write-Host "[$Label] jdeps optional module absent (allowed): $m - $($optionalModules[$m])"
    }
}
$missingHard = @($missing | Where-Object { -not $optionalModules.ContainsKey($_) })
if ($missingHard.Count) {
    throw "[$Label] runtime image missing jdeps-required modules: $($missingHard -join ',') - add them to nativeDistributions.modules in app/build.gradle.kts"
}
Write-Host "[$Label] JDEPS-OK: all required modules present in runtime image"

# 3. Class-resolution probe under exactly the packaged module set.
$probeSource = Join-Path $PSScriptRoot 'CheckDesktopModules.java'
$work = Join-Path ([IO.Path]::GetTempPath()) ('flylink-module-probe-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $work | Out-Null
try {
    & $javac -proc:none -encoding UTF-8 -d $work $probeSource
    if ($LASTEXITCODE -ne 0) { throw "[$Label] probe compilation failed" }
    $moduleList = $modules -join ','
    & $java "-Duser.home=$work" --limit-modules $moduleList `
        --add-modules $moduleList -cp "$work;$($cp -join ';')" CheckDesktopModules
    if ($LASTEXITCODE -ne 0) {
        throw "[$Label] account/Portal classes do not resolve under packaged modules"
    }
    Write-Host "[$Label] PROBE-OK: account/Portal classes resolve under packaged modules"
} finally {
    Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
}

# 4. Real launch: main window must appear, stay responsive, exit on
#    close. Pre-seed minimizeToTray=false so CloseMainWindow means
#    exit (the product default hides to tray).
$settingsDir = Join-Path $env:USERPROFILE '.flylink'
New-Item -ItemType Directory -Force $settingsDir | Out-Null
Set-Content -LiteralPath (Join-Path $settingsDir 'settings.properties') `
    -Value @('autoConnect=false', 'minimizeToTray=false') -Encoding ASCII
Write-Host "[$Label] seeded settings at $settingsDir (USERPROFILE=$env:USERPROFILE)"
# Also seed plausible alternate homes: if the packaged launcher sets
# user.home elsewhere, the close action would fall back to the
# hide-to-tray default and the process would linger in the tray.
foreach ($alt in @(
        (Join-Path $env:APPDATA 'FlyLink'),
        (Join-Path $env:LOCALAPPDATA 'FlyLink'),
        (Join-Path $AppRoot '.flylink'))) {
    New-Item -ItemType Directory -Force $alt | Out-Null
    Set-Content -LiteralPath (Join-Path $alt 'settings.properties') `
        -Value @('autoConnect=false', 'minimizeToTray=false') -Encoding ASCII
}

# CI runners have no real GPU/display pipeline for Skiko's default
# render API; force software rendering for the acceptance launch
# (product default unchanged). JAVA_TOOL_OPTIONS is honoured by the
# jpackage launcher JVM.
$env:JAVA_TOOL_OPTIONS = '-Dskiko.renderApi=SOFTWARE'
$stdoutLog = Join-Path ([IO.Path]::GetTempPath()) "flylink-$Label-stdout.log"
$stderrLog = Join-Path ([IO.Path]::GetTempPath()) "flylink-$Label-stderr.log"
$proc = Start-Process -FilePath $appExe -PassThru `
    -RedirectStandardOutput $stdoutLog -RedirectStandardError $stderrLog
# Enumerate top-level windows owned by the process: MainWindowTitle
# alone can stay empty in a CI session even when a window exists.
Add-Type -Namespace FlyLinkCi -Name Win32 -MemberDefinition @'
[DllImport("user32.dll")] public static extern bool EnumWindows(EnumWindowsProc cb, IntPtr lParam);
public delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);
[DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);
[DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int GetWindowText(IntPtr hWnd, System.Text.StringBuilder text, int count);
[DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr hWnd);
[DllImport("user32.dll")] public static extern bool PostMessage(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);
[DllImport("user32.dll")] public static extern IntPtr SendMessage(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);
[DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hWnd);
'@
function Get-ProcessWindows([int]$ProcessId) {
    $found = [System.Collections.Generic.List[object]]::new()
    $cb = [FlyLinkCi.Win32+EnumWindowsProc] {
        param($hWnd, $lParam)
        $owner = 0
        [void][FlyLinkCi.Win32]::GetWindowThreadProcessId($hWnd, [ref]$owner)
        if ($owner -eq $ProcessId) {
            $sb = [System.Text.StringBuilder]::new(256)
            [void][FlyLinkCi.Win32]::GetWindowText($hWnd, $sb, 256)
            $found.Add([pscustomobject]@{
                Handle = $hWnd; Owner = [int]$owner; Title = $sb.ToString()
                Visible = [FlyLinkCi.Win32]::IsWindowVisible($hWnd)
            })
        }
        return $true
    }
    [void][FlyLinkCi.Win32]::EnumWindows($cb, [IntPtr]::Zero)
    return $found
}
try {
    $deadline = (Get-Date).AddSeconds(90)
    $title = ''
    $lastDiag = Get-Date
    while ((Get-Date) -lt $deadline) {
        if ($proc.HasExited) {
            throw "[$Label] FlyLink.exe exited early (code $($proc.ExitCode)) before main window appeared - startup failure"
        }
        $proc.Refresh()
        $title = $proc.MainWindowTitle
        if ($title -eq 'FlinkVPN' -and $proc.MainWindowHandle -ne 0) { break }
        $candidatePids = @($proc.Id) + @(Get-CimInstance Win32_Process |
            Where-Object { $_.ParentProcessId -eq $proc.Id } |
            ForEach-Object { [int]$_.ProcessId })
        $wins = @($candidatePids | ForEach-Object { Get-ProcessWindows $_ })
        $main = $wins | Where-Object { $_.Visible -and $_.Title -eq 'FlinkVPN' } |
            Select-Object -First 1
        if ($main) { $title = $main.Title; break }
        if (((Get-Date) - $lastDiag).TotalSeconds -ge 15) {
            $lastDiag = Get-Date
            $desc = ($wins | ForEach-Object {
                "hwnd=$($_.Handle) visible=$($_.Visible) title='$($_.Title)'"
            }) -join '; '
            $children = @(Get-CimInstance Win32_Process |
                Where-Object { $_.ParentProcessId -eq $proc.Id } |
                ForEach-Object { "$($_.Name)#$($_.ProcessId)" }) -join ','
            $threads = @($proc.Threads | ForEach-Object { $_.ThreadState }) -join ','
            Write-Host "[$Label] waiting for window: pid=$($proc.Id) session=$($proc.SessionId) cpu=$($proc.CPU) threads=[$threads] children=[$children] windows=[$desc]"
        }
        Start-Sleep -Milliseconds 500
    }
    if ($title -ne 'FlinkVPN') {
        throw "[$Label] main window 'FlinkVPN' did not appear within 90s (title='$title')"
    }
    Write-Host "[$Label] LAUNCH-OK: main window appeared (pid $($proc.Id), title '$title')"
    # Stay-alive + responsive check: account init happens before the
    # window, so a class-loading failure would already have killed
    # the process; also give async restore a few seconds to crash.
    Start-Sleep -Seconds 5
    $proc.Refresh()
    if ($proc.HasExited) {
        throw "[$Label] FlyLink.exe exited shortly after launch (code $($proc.ExitCode))"
    }
    if (-not $proc.Responding) {
        throw "[$Label] FlyLink.exe main window not responding"
    }
    Write-Host "[$Label] RESPONSIVE-OK: window responsive after 5s"
    # GUI memory budget (v0.1.17): sum working set of every
    # FlyLink.exe (launcher + GUI child), same figure Task
    # Manager shows Yi. Interface budget is 250 MB.
    $guiProcs = @(Get-Process -Name FlyLink -ErrorAction SilentlyContinue)
    $guiBytes = ($guiProcs | Measure-Object WorkingSet64 -Sum).Sum
    $guiMb = [math]::Round($guiBytes / 1MB, 1)
    Write-Host "[$Label] GUI-MEMORY workingSetMB=$guiMb processes=$($guiProcs.Count)"
    if ($guiMb -gt 250) {
        throw "[$Label] GUI working set ${guiMb}MB exceeds 250MB budget"
    }
    Write-Host "[$Label] GUI-MEMORY-OK: ${guiMb}MB within 250MB budget"

    # Single instance: a second launch (shortcut double-click) must
    # wake the existing window and exit, never open a second GUI.
    # The jpackage launcher spawns a child FlyLink.exe, so count
    # root instances (parent is not FlyLink.exe), not raw processes.
    function Get-FlyLinkRoots {
        $all = @(Get-CimInstance Win32_Process -Filter "Name='FlyLink.exe'")
        $ids = @($all | ForEach-Object { [int]$_.ProcessId })
        return @($all | Where-Object { [int]$_.ParentProcessId -notin $ids })
    }
    $rootsBefore = @(Get-FlyLinkRoots)
    if ($rootsBefore.Count -ne 1) {
        throw "[$Label] expected 1 FlyLink root instance, found $($rootsBefore.Count)"
    }
    $second = Start-Process -FilePath $appExe -PassThru
    if (-not $second.WaitForExit(30000)) {
        Stop-Process -Id $second.Id -Force -ErrorAction SilentlyContinue
        throw "[$Label] second launch did not exit within 30s (second window?)"
    }
    if ($second.ExitCode -ne 0) {
        throw "[$Label] second launch exit code $($second.ExitCode), expected 0"
    }
    Start-Sleep -Seconds 2
    $rootsAfter = @(Get-FlyLinkRoots)
    if ($rootsAfter.Count -ne 1 -or
        [int]$rootsAfter[0].ProcessId -ne [int]$rootsBefore[0].ProcessId) {
        throw "[$Label] single-instance violated: roots before=$($rootsBefore.ProcessId -join ',') after=$($rootsAfter.ProcessId -join ',')"
    }
    if ($proc.HasExited) {
        throw "[$Label] first instance died when second launch woke it"
    }
    Write-Host "[$Label] SINGLE-INSTANCE-OK: second launch exited 0, one root instance (pid $($rootsAfter[0].ProcessId)) kept"

    # Close with retries: CloseMainWindow can transiently return
    # false in a CI session, and MainWindowHandle can be 0 even when
    # the window exists, so also send WM_CLOSE to the enumerated
    # window. Success is the process exiting, not the send result.
    # Prefer a real close-button click via UI Automation: a raw
    # WM_CLOSE was observed to dispose the AWT window without the
    # Compose onCloseRequest callback firing in the CI session.
    try {
        Add-Type -AssemblyName UIAutomationClient
        Add-Type -AssemblyName UIAutomationTypes
        $candidatePids = @($proc.Id) + @(Get-CimInstance Win32_Process |
            Where-Object { $_.ParentProcessId -eq $proc.Id } |
            ForEach-Object { [int]$_.ProcessId })
        $mainWin = @($candidatePids | ForEach-Object { Get-ProcessWindows $_ }) |
            Where-Object { $_.Visible -and $_.Title -eq 'FlinkVPN' } |
            Select-Object -First 1
        $winEl = $null
        if ($mainWin) {
            $winEl = [System.Windows.Automation.AutomationElement]::FromHandle(
                $mainWin.Handle)
        }
        Write-Host "[$Label] UIA window owner=$($mainWin.Owner) handle=$($mainWin.Handle)"
        if ($winEl) {
            $btnCond = [System.Windows.Automation.AndCondition]::new(
                [System.Windows.Automation.PropertyCondition]::new(
                    [System.Windows.Automation.AutomationElement]::ControlTypeProperty,
                    [System.Windows.Automation.ControlType]::Button),
                [System.Windows.Automation.PropertyCondition]::new(
                    [System.Windows.Automation.AutomationElement]::NameProperty,
                    'Close'))
            $btn = $winEl.FindFirst(
                [System.Windows.Automation.TreeScope]::Descendants, $btnCond)
            if ($btn) {
                $invoke = $btn.GetCurrentPattern(
                    [System.Windows.Automation.InvokePattern]::Pattern)
                $invoke.Invoke()
                Write-Host "[$Label] close button invoked via UI Automation"
            } else {
                Write-Host "[$Label] UI Automation: Close button not found"
            }
        } else {
            Write-Host "[$Label] UI Automation: window element not found"
        }
    } catch {
        Write-Host "[$Label] UI Automation close failed: $($_.Exception.Message)"
    }
    Start-Sleep -Seconds 5
    if (-not $proc.HasExited) {
        # Alt+F4 fallback: a real keystroke close, unlike raw WM_CLOSE.
        try {
            $candidatePids = @($proc.Id) + @(Get-CimInstance Win32_Process |
                Where-Object { $_.ParentProcessId -eq $proc.Id } |
                ForEach-Object { [int]$_.ProcessId })
            $mainWin = @($candidatePids | ForEach-Object { Get-ProcessWindows $_ }) |
                Where-Object { $_.Visible -and $_.Title -eq 'FlinkVPN' } |
                Select-Object -First 1
            if ($mainWin) {
                [void][FlyLinkCi.Win32]::SetForegroundWindow($mainWin.Handle)
                Start-Sleep -Milliseconds 500
                Add-Type -AssemblyName System.Windows.Forms
                [System.Windows.Forms.SendKeys]::SendWait('%{F4}')
                Write-Host "[$Label] Alt+F4 sent"
                Start-Sleep -Seconds 5
            }
        } catch {
            Write-Host "[$Label] Alt+F4 failed: $($_.Exception.Message)"
        }
    }
    $closeDeadline = (Get-Date).AddSeconds(20)
    while (-not $proc.HasExited -and (Get-Date) -lt $closeDeadline) {
        $proc.Refresh()
        [void]$proc.CloseMainWindow()
        $candidatePids = @($proc.Id) + @(Get-CimInstance Win32_Process |
            Where-Object { $_.ParentProcessId -eq $proc.Id } |
            ForEach-Object { [int]$_.ProcessId })
        $main = @($candidatePids | ForEach-Object { Get-ProcessWindows $_ }) |
            Where-Object { $_.Visible -and $_.Title -eq 'FlinkVPN' } |
            Select-Object -First 1
        if ($main) {
            [void][FlyLinkCi.Win32]::SetForegroundWindow($main.Handle)
            [void][FlyLinkCi.Win32]::SendMessage(
                $main.Handle, 0x0010, [IntPtr]::Zero, [IntPtr]::Zero)
        }
        Start-Sleep -Milliseconds 1000
        if (-not $proc.HasExited) {
            $wins = @(Get-ProcessWindows $proc.Id)
            $desc = ($wins | ForEach-Object {
                "hwnd=$($_.Handle) visible=$($_.Visible) title='$($_.Title)'"
            }) -join '; '
            Write-Host "[$Label] after close attempt: windows=[$desc]"
        }
    }
    if (-not $proc.WaitForExit(30000)) {
        throw "[$Label] FlyLink.exe did not exit within 30s of window close"
    }
    Write-Host "[$Label] EXIT-OK: normal exit, code $($proc.ExitCode)"
    if ($proc.ExitCode -ne 0) {
        throw "[$Label] FlyLink.exe exit code $($proc.ExitCode), expected 0"
    }
} finally {
    if (-not $proc.HasExited) {
        Write-Host "[$Label] cleanup: killing leftover FlyLink.exe pid $($proc.Id)"
        Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
        $proc.WaitForExit(10000) | Out-Null
    }
    $seeded = Join-Path $settingsDir 'settings.properties'
    if (Test-Path $seeded) {
        Write-Host "[$Label] settings after run: $((Get-Content $seeded -Raw) -replace "`r?`n", '; ')"
    }
    foreach ($log in @($stdoutLog, $stderrLog)) {
        if ((Test-Path $log) -and (Get-Item $log).Length -gt 0) {
            Write-Host "[$Label] --- $log ---"
            Get-Content $log -Tail 40 | ForEach-Object { Write-Host "[$Label] $_" }
        }
    }
}
Write-Host "[$Label] INSTALLED-APP-OK: modules + probe + launch + responsive + normal exit"
