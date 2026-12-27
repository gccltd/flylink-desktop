# Build the unified MSI with WiX v3 from the Compose app image.
# Installer UI is Simplified Chinese: Product Language=2052 and
# light -cultures:zh-cn pull WiX UI strings from the zh-cn .wxl;
# custom strings below are Chinese. Keep this file UTF-8 (BOM) so
# Windows PowerShell 5.1 also reads the Chinese literals correctly.
#
# Why not jpackage's MSI: jpackage cannot register a Windows Service
# and cannot sign FlyLink.exe inside the package. This script
# harvests the app image into a generated .wxs (one component per
# file, deterministic GUIDs), attaches ServiceInstall/ServiceControl
# to the flylink-engine.exe component (LocalSystem, auto-start,
# stop+remove on uninstall, start on install), adds Start-menu and
# desktop shortcuts, and keeps the historical upgradeUuid so this
# MSI upgrades the jpackage test packages in place.
#
# Display name is FlinkVPN (Yi 2026-12-23, matching the logo):
# ProductName/installer UI, Start-menu folder, shortcut names and
# the uninstall-list entry all read FlinkVPN. The UpgradeCode is
# UNCHANGED and MajorUpgrade stays on, so a FlinkVPN MSI upgrades
# an old FlyLink-named install in place instead of double-installing
# (CI proves this by installing a -ProductName FlyLink build first).
# Internal identities do not change: FlyLink.exe, the FlyLinkEngine
# service name, the install folder and component GUIDs stay as-is.
#
# Kill Switch gate is on by default (verified on lucky
# 2026-12-21); the user's Settings switch decides per
# connection. FLYLINK_ALLOW_KILL_SWITCH=0 disables ALL WFP
# (kill switch + always-on DNS leak guard; logged, status
# dnsGuardArmed=false).
#
# Isolated-backend grant-keys wiring (Yi approved 2026-12-20): the
# installer may pass the public MSI property
#   msiexec /i FlyLink.msi FLYLINK_GRANT_KEYS_URL=<url>
# where <url> is the isolated backend's grant-keys URL (http loopback
# or https FlyLink-owned domain, path /api/desktop/grant-keys). A
# Launch after install (v0.1.13, Yi): a manual install and the
# in-app capsule update (/passive) both end with the main window
# open in the foreground as the ordinary interactive user. A
# commit custom action (sequenced Before InstallFinalize per
# ICE77; Execute="commit" still runs it only after the install
# script succeeds) runs the helper's
# launch-gui verb (SYSTEM -> console-session user token, never
# elevated, never session 0). Suppression: the verb receives
# [UILevel] and gates itself -- interactive installs launch,
# silent installs (UILevel=2, /quiet) launch only when a fresh
# "installing" update status proves this is the update
# watchdog's msiexec (its own relaunch derived a nonexistent
# Engine\FlyLink.exe path in v0.2.10, so the MSI commit action,
# which knows [INSTALLFOLDER]FlyLink.exe, must not stay silent
# for updates; CI /quiet installs have no such status and still
# launch nothing). FLYLINK_LAUNCH_AFTER_INSTALL=0 suppresses
# any install explicitly. Uninstall/major-upgrade removal never
# launches (NOT REMOVE). Return="ignore": a launch failure can
# never roll the install back.
#
# deferred, elevated custom action then runs the helper's
# apply-grant-keys-url verb, which re-validates the URL and writes it
# into the FlyLinkEngine service Environment registry value before
# StartServices; an invalid URL fails the install. Without the
# property nothing is written and the helper uses the production
# grant-keys origin. Upgrading without the property clears a
# previously written override (old service is removed first).
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$AppImageDir,
    [Parameter(Mandatory)][string]$Version,
    [Parameter(Mandatory)][string]$OutMsi,
    # Display name only (ProductName/shortcuts/menu/uninstall list).
    # Default FlinkVPN; CI passes FlyLink solely to build an
    # old-name package proving the upgrade path. Never ship that.
    [string]$ProductName = "FlinkVPN"
)
$ErrorActionPreference = 'Stop'
$upgradeUuid = "ae643e6f-8ce9-45ab-b282-5650b74d3bc3"
$appImageDir = (Resolve-Path -LiteralPath $AppImageDir).Path
if (-not (Test-Path (Join-Path $appImageDir "FlyLink.exe"))) {
    throw "app image has no FlyLink.exe: $appImageDir"
}
$engineExe = Get-ChildItem $appImageDir -Recurse -Filter flylink-engine.exe |
    Select-Object -First 1
if (-not $engineExe) { throw "app image has no flylink-engine.exe (Engine staging missing)" }

function XmlEscape([string]$s) {
    return [System.Security.SecurityElement]::Escape($s)
}
function DeterministicGuid([string]$seed) {
    $md5 = [System.Security.Cryptography.MD5]::Create()
    try {
        $bytes = $md5.ComputeHash([Text.Encoding]::UTF8.GetBytes("flylink-msi:$seed"))
    } finally { $md5.Dispose() }
    return ([guid]::new($bytes)).ToString().ToUpperInvariant()
}

$files = Get-ChildItem $appImageDir -Recurse -File | Sort-Object FullName
$dirs = @{}
$components = New-Object System.Text.StringBuilder
$componentRefs = New-Object System.Text.StringBuilder
$index = 0
$engineFileId = $null
foreach ($file in $files) {
    $index++
    $rel = $file.FullName.Substring($appImageDir.Length).TrimStart('\')
    $relDir = Split-Path $rel -Parent
    $dirId = "INSTALLFOLDER"
    if ($relDir) {
        # Register each directory level once.
        $parts = $relDir -split '\\'
        $accum = ""
        foreach ($part in $parts) {
            $accum = if ($accum) { "$accum\$part" } else { $part }
            if (-not $dirs.ContainsKey($accum)) {
                $parent = if ($accum -eq $part) { "INSTALLFOLDER" } else {
                    $dirs[($accum.Substring(0, $accum.Length - $part.Length - 1))]
                }
                $dirs[$accum] = "dir_$($dirs.Count + 1)"
                [void]$components.AppendLine(
                    "    <DirectoryRef Id=`"$parent`"><Directory Id=`"$($dirs[$accum])`" Name=`"$(XmlEscape $part)`" /></DirectoryRef>")
            }
        }
        $dirId = $dirs[$relDir]
    }
    $compId = "cmp_$index"
    $fileId = "fil_$index"
    $guid = DeterministicGuid $rel
    [void]$components.AppendLine("    <DirectoryRef Id=`"$dirId`">")
    [void]$components.AppendLine("      <Component Id=`"$compId`" Guid=`"$guid`" Win64=`"yes`">")
    [void]$components.AppendLine(
        "        <File Id=`"$fileId`" Source=`"$(XmlEscape $file.FullName)`" KeyPath=`"yes`" />")
    if ($file.FullName -eq $engineExe.FullName) {
        $engineFileId = $fileId
        [void]$components.AppendLine(@"
        <ServiceInstall Id="FlyLinkEngineInstall" Name="FlyLinkEngine"
            DisplayName="$ProductName Engine"
            Description="$ProductName 特权引擎辅助程序（Named Pipe IPC、Wintun）。由 $ProductName 桌面应用安装；请勿手动启动。"
            Type="ownProcess" Start="auto" ErrorControl="normal"
            Account="LocalSystem" Vital="yes" />
        <ServiceControl Id="FlyLinkEngineControl" Name="FlyLinkEngine"
            Start="install" Stop="both" Remove="uninstall" Wait="yes" />
        <util:ServiceConfig ServiceName="FlyLinkEngine"
            FirstFailureActionType="restart" SecondFailureActionType="restart"
            ThirdFailureActionType="restart" RestartServiceDelayInSeconds="5"
            ResetPeriodInDays="1" />
"@)
    }
    [void]$components.AppendLine("      </Component>")
    [void]$components.AppendLine("    </DirectoryRef>")
    [void]$componentRefs.AppendLine("      <ComponentRef Id=`"$compId`" />")
}

$wxs = @"
<?xml version="1.0" encoding="UTF-8"?>
<Wix xmlns="http://schemas.microsoft.com/wix/2006/wi"
     xmlns:util="http://schemas.microsoft.com/wix/UtilExtension">
  <Product Id="*" Name="$ProductName" Language="2052" Version="$Version"
      Manufacturer="FlinkVPN" UpgradeCode="$upgradeUuid">
    <Package InstallerVersion="500" Compressed="yes" InstallScope="perMachine"
        InstallPrivileges="elevated" Platform="x64"
        Description="$ProductName 桌面客户端（开发构建，自签名测试包）" />
    <!-- AllowSameVersionUpgrades: test packages all carry version
         0.1.0, and without this every reinstall stacked another
         product entry instead of upgrading in place (18 duplicate
         FlyLink entries found on the test machine 2026-12-22). -->
    <MajorUpgrade Schedule="afterInstallInitialize" AllowSameVersionUpgrades="yes"
        DowngradeErrorMessage="已安装更高版本的 $ProductName。" />
    <!-- Upgrade/uninstall while the GUI is running (including
         hidden in the tray, where WM_CLOSE only hides it): kill
         FlyLink.exe before files are replaced instead of failing
         on locked files, scheduling a reboot, or leaving the old
         GUI running against new files (a later shortcut click
         would then wake the OLD version). GUI only: the
         FlyLinkEngine service and any live tunnel are separate
         and keep running; GUI settings are persisted on change.
         NOT util:CloseApplication: its generated WixCloseApplications
         action has no ignore-failure option, so a GUI it cannot
         close (elevated, another session) fails the whole install
         with MSI error 1722 (real-machine upgrade, 2026-12-22).
         taskkill with Return="ignore" is best-effort only: no
         process (exit 128), an elevated GUI the impersonated
         action cannot kill, or a missing taskkill can never roll
         the install back. The deferred elevated twin below covers
         an elevated GUI before InstallFiles. Note the OLD package
         being removed by MajorUpgrade still carries its own
         CloseApplication; closing FlyLink from the tray before
         this one upgrade avoids that path. -->
    <!-- Engine binary (GUI subsystem) kills the GUI hidden:
         taskkill ExeCommand flashed terminals, WixQuietExec
         did not kill in CI (Yi 2026-12-23). -->
    <Binary Id="EngineBinary" SourceFile="$($engineExe.FullName)" />
    <CustomAction Id="CloseFlyLinkGui" BinaryKey="EngineBinary"
        ExeCommand="service kill-gui"
        Execute="immediate" Return="ignore" />
    <CustomAction Id="CloseFlyLinkGuiElevated" BinaryKey="EngineBinary"
        ExeCommand="service kill-gui"
        Execute="deferred" Impersonate="no" Return="ignore" />
    <MediaTemplate EmbedCab="yes" />
    <Property Id="ARPCOMMENTS">开发构建。自签名测试包；SmartScreen 会弹出警告。非正式发布版。</Property>
    <!-- Public, command-line settable; Secure so it survives into the
         elevated deferred phase. Empty = production grant-keys. -->
    <Property Id="FLYLINK_GRANT_KEYS_URL" Secure="yes" />
    <!-- Launch the main window after install (default on for
         interactive installs and silent update installs; =0
         suppresses; the launch-gui verb applies the UILevel
         gate). Secure so the value survives into the commit
         phase. -->
    <Property Id="FLYLINK_LAUNCH_AFTER_INSTALL" Secure="yes" Value="1" />
    <Directory Id="TARGETDIR" Name="SourceDir">
      <Directory Id="ProgramFiles64Folder">
        <Directory Id="INSTALLFOLDER" Name="FlyLink" />
      </Directory>
      <Directory Id="ProgramMenuFolder">
        <Directory Id="ProgramMenuDir" Name="$ProductName" />
      </Directory>
      <Directory Id="DesktopFolder" Name="Desktop" />
      <Directory Id="SystemFolder" Name="System32" />
    </Directory>
$($components.ToString())
    <DirectoryRef Id="ProgramMenuDir">
      <Component Id="cmp_shortcut_menu" Guid="$(DeterministicGuid 'shortcut-menu')" Win64="yes">
        <Shortcut Id="shortcut_menu" Name="$ProductName" Description="$ProductName 桌面客户端"
            Target="[INSTALLFOLDER]FlyLink.exe" WorkingDirectory="INSTALLFOLDER" />
        <RegistryValue Root="HKCU" Key="Software\FlyLink" Name="installed"
            Type="integer" Value="1" KeyPath="yes" />
        <RemoveFolder Id="remove_menu_dir" On="uninstall" />
      </Component>
    </DirectoryRef>
    <DirectoryRef Id="DesktopFolder">
      <Component Id="cmp_shortcut_desktop" Guid="$(DeterministicGuid 'shortcut-desktop')" Win64="yes">
        <Shortcut Id="shortcut_desktop" Name="$ProductName" Description="$ProductName 桌面客户端"
            Target="[INSTALLFOLDER]FlyLink.exe" WorkingDirectory="INSTALLFOLDER" />
        <RegistryValue Root="HKCU" Key="Software\FlyLink" Name="desktopShortcut"
            Type="integer" Value="1" KeyPath="yes" />
      </Component>
    </DirectoryRef>
    <Feature Id="Complete" Level="1">
$($componentRefs.ToString())
      <ComponentRef Id="cmp_shortcut_menu" />
      <ComponentRef Id="cmp_shortcut_desktop" />
    </Feature>
    <!-- Install-user SID capture, both Return="ignore": with
         Return="check" a capture failure rolled the whole install
         back (MSI error 1722, real-machine upgrade 2026-12-22).
         The impersonated action records the exact installing-user
         SID but can be blocked writing install-user.sid when
         ProgramData\FlyLinkEngine was created by the LocalSystem
         service / an elevated install; the elevated twin resolves
         the MSI LogonUser account and writes as SYSTEM, which
         that ACL cannot block. Either succeeding is enough. -->
    <CustomAction Id="CaptureInstallUser" FileKey="$engineFileId"
        ExeCommand="service capture-user" Execute="deferred"
        Impersonate="yes" Return="ignore" />
    <CustomAction Id="CaptureInstallUserElevated" FileKey="$engineFileId"
        ExeCommand="service capture-user-for &quot;[LogonUser]&quot;"
        Execute="deferred" Impersonate="no" Return="ignore" />
    <!-- Deferred elevated action runs the helper verb that
         validates the URL and writes the service Environment. The
         command line is formatted from the Secure public property
         when the install script is generated. (CustomActionData
         was tried first: MSI scheduled the exe with an empty
         Target, so the helper started serving and install hung —
         CI run 50600330778. Do not reintroduce it.) -->
    <!-- Deferred elevated: restart the service after StartServices
         so an upgrade never leaves the old helper binary / stale
         pipe DACL serving the new GUI (IPC_UNAUTHORIZED on every
         connect, Yi v0.1.10). Return="ignore": a restart problem
         must never roll the install back; the helper logs it. -->
    <CustomAction Id="EnsureEngineRunning" FileKey="$engineFileId"
        ExeCommand="service ensure-running" Execute="deferred"
        Impersonate="no" Return="ignore" />
    <!-- Commit action: sequenced Before InstallFinalize (ICE77:
         in-script actions must sit between InstallInitialize and
         InstallFinalize), but Execute="commit" means it actually
         runs only after the install script succeeded (never on
         rollback/uninstall), elevated as SYSTEM; the helper verb
         re-targets the GUI to the interactive ordinary user.
         BinaryKey (embedded copy) so the action does not depend
         on installed-file state. -->
    <CustomAction Id="LaunchFlyLinkGui" BinaryKey="EngineBinary"
        ExeCommand="service launch-gui &quot;[INSTALLFOLDER]FlyLink.exe&quot; [UILevel]"
        Execute="commit" Impersonate="no" Return="ignore" />
    <CustomAction Id="ApplyGrantKeysUrl" FileKey="$engineFileId"
        ExeCommand="service apply-grant-keys-url &quot;[FLYLINK_GRANT_KEYS_URL]&quot;"
        Execute="deferred" Impersonate="no" Return="check" />
    <InstallUISequence>
      <Custom Action="CloseFlyLinkGui" Before="ExecuteAction" />
    </InstallUISequence>
    <InstallExecuteSequence>
      <Custom Action="CloseFlyLinkGui" Before="InstallInitialize" />
      <Custom Action="CloseFlyLinkGuiElevated" Before="InstallFiles" />
      <Custom Action="CaptureInstallUser" After="InstallFiles">NOT REMOVE</Custom>
      <Custom Action="CaptureInstallUserElevated" After="CaptureInstallUser">NOT REMOVE</Custom>
      <Custom Action="ApplyGrantKeysUrl" After="InstallServices">FLYLINK_GRANT_KEYS_URL AND NOT REMOVE</Custom>
      <Custom Action="EnsureEngineRunning" After="StartServices">NOT REMOVE</Custom>
      <!-- UILevel: 2=/quiet (silent; verb launches only for a
           fresh installing update status, so CI launches
           nothing but the watchdog's silent update relaunches
           the GUI), 3=/passive (capsule update, relaunch to
           foreground), 5=full UI (manual double-click, launch).
           The verb receives [UILevel] and applies the gate;
           FLYLINK_LAUNCH_AFTER_INSTALL=0 still suppresses here.
           Before InstallFinalize satisfies ICE77 for the commit
           action; commit execution still happens only after the
           install completes successfully. -->
      <Custom Action="LaunchFlyLinkGui" Before="InstallFinalize">NOT REMOVE AND FLYLINK_LAUNCH_AFTER_INSTALL&lt;&gt;"0"</Custom>
    </InstallExecuteSequence>
    <UIRef Id="WixUI_Minimal" />
  </Product>
</Wix>
"@
$workDir = Join-Path ([IO.Path]::GetTempPath()) ("flylink-wix-" + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force $workDir | Out-Null
$wxsPath = Join-Path $workDir "FlyLink.wxs"
Set-Content -LiteralPath $wxsPath -Value $wxs -Encoding UTF8
$outDir = Split-Path -Parent $OutMsi
if ($outDir) { New-Item -ItemType Directory -Force $outDir | Out-Null }
& candle.exe -nologo -arch x64 -ext WixUtilExtension -ext WixUIExtension `
    -out (Join-Path $workDir "FlyLink.wixobj") $wxsPath
if ($LASTEXITCODE -ne 0) { throw "candle failed" }
& light.exe -nologo -cultures:zh-cn -ext WixUtilExtension -ext WixUIExtension `
    -out $OutMsi (Join-Path $workDir "FlyLink.wixobj")
if ($LASTEXITCODE -ne 0) { throw "light failed" }
$msi = Get-Item $OutMsi
Write-Host "BUILD-MSI-OK: $($msi.FullName) $($msi.Length) bytes version=$Version files=$($files.Count)"
