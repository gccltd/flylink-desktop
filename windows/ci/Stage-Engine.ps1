# Stage pinned Mihomo + Wintun + licenses + SBOM into app resources.
# Downloads ONLY the exact assets named in release/*-pin.json and
# verifies zip + inner binary SHA-256 against the pin; any mismatch
# fails the build. Binaries are never committed. Internal test
# package only: external distribution still needs the corresponding
# source mirror (see release/licenses/THIRD_PARTY_NOTICES.txt).
[CmdletBinding()]
param(
    [string]$ResourcesDir = "app/resources/windows-x64"
)
$ErrorActionPreference = 'Stop'
$engineDir = Join-Path $ResourcesDir "Engine"
$licensesDir = Join-Path $ResourcesDir "licenses"
New-Item -ItemType Directory -Force $engineDir, $licensesDir | Out-Null

function Get-PinnedAsset {
    param([string]$PinPath, [string]$InnerEntry, [string]$DestName)
    $pin = Get-Content -LiteralPath $PinPath -Raw | ConvertFrom-Json
    $zip = Join-Path $env:RUNNER_TEMP $pin.asset
    if (-not $env:RUNNER_TEMP) { $zip = Join-Path ([IO.Path]::GetTempPath()) $pin.asset }
    Write-Host "downloading $($pin.source)"
    Invoke-WebRequest -Uri $pin.source -OutFile $zip -UseBasicParsing
    $zipHash = (Get-FileHash $zip -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($zipHash -ne $pin.assetSha256) {
        throw "pin mismatch: $($pin.asset) sha256=$zipHash pinned=$($pin.assetSha256)"
    }
    Write-Host "PIN-OK zip $($pin.asset) sha256=$zipHash"
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [System.IO.Compression.ZipFile]::OpenRead($zip)
    try {
        $entry = $archive.Entries | Where-Object { $_.FullName -eq $InnerEntry } | Select-Object -First 1
        if (-not $entry) { throw "inner entry $InnerEntry not found in $($pin.asset)" }
        $dest = Join-Path $engineDir $DestName
        [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $dest, $true)
    } finally { $archive.Dispose() }
    $innerHash = (Get-FileHash $dest -Algorithm SHA256).Hash.ToLowerInvariant()
    $want = if ($pin.innerExeSha256) { $pin.innerExeSha256 } else { $pin.innerDllSha256 }
    if ($innerHash -ne $want) {
        throw "pin mismatch: $DestName sha256=$innerHash pinned=$want"
    }
    Write-Host "PIN-OK $DestName sha256=$innerHash"
    return $pin
}

$mihomoPin = Get-PinnedAsset -PinPath "release/mihomo-pin.json" `
    -InnerEntry "mihomo-windows-amd64-v1.exe" -DestName "mihomo.exe"
$wintunPin = Get-PinnedAsset -PinPath "release/wintun-pin.json" `
    -InnerEntry "wintun/bin/amd64/wintun.dll" -DestName "wintun.dll"

# Helper compiled-in pins must match the reviewed pin files.
$pinsGo = Get-Content -LiteralPath "windows/helper/cmd/flylink-engine/pins.go" -Raw
if ($pinsGo -notmatch [regex]::Escape($mihomoPin.innerExeSha256)) {
    throw "pins.go defaultMihomoSHA256 does not match release/mihomo-pin.json"
}
if ($pinsGo -notmatch [regex]::Escape($wintunPin.innerDllSha256)) {
    throw "pins.go defaultWintunSHA256 does not match release/wintun-pin.json"
}
Write-Host "PIN-OK helper compiled-in pins match pin files"

# Full bundled-license set: GPL/Wintun for the engine, Lucide (ISC/MIT)
# for the in-app glyphs, Noto Sans SC OFL for the bundled font, plus
# the shared notices file. Every staged file must exist and be
# non-empty, byte-identical to release/licenses/.
$licenseFiles = @(
    "GPL-3.0.txt", "Wintun-LICENSE.txt", "LUCIDE-LICENSE.txt",
    "NOTO-SANS-SC-OFL.txt", "THIRD_PARTY_NOTICES.txt"
)
foreach ($name in $licenseFiles) {
    $src = Join-Path "release/licenses" $name
    if (-not (Test-Path $src) -or (Get-Item $src).Length -eq 0) {
        throw "license source missing/empty: $src"
    }
    Copy-Item $src $licensesDir -Force
    $staged = Join-Path $licensesDir $name
    if ((Get-FileHash $src -Algorithm SHA256).Hash -ne
        (Get-FileHash $staged -Algorithm SHA256).Hash) {
        throw "staged license differs from source: $name"
    }
    Write-Host "LICENSE-OK $name"
}

# Minimal SPDX 2.3 SBOM for the bundled components: engine binaries
# plus the Lucide glyphs and Noto Sans SC font that ship in the app.
# This is an inventory of what ships in Engine/ + licenses/, not a
# full dependency SBOM of Mihomo's Go modules (release gate, see
# notices).
$helperExe = Join-Path $engineDir "flylink-engine.exe"
$packages = @(
    [ordered]@{
        name = "mihomo"; SPDXID = "SPDXRef-Package-mihomo"
        versionInfo = $mihomoPin.version; downloadLocation = $mihomoPin.source
        filesAnalyzed = $false; licenseConcluded = "GPL-3.0-only"
        checksums = @([ordered]@{ algorithm = "SHA256"; checksumValue = $mihomoPin.innerExeSha256 })
    },
    [ordered]@{
        name = "wintun"; SPDXID = "SPDXRef-Package-wintun"
        versionInfo = $wintunPin.version; downloadLocation = $wintunPin.source
        filesAnalyzed = $false; licenseConcluded = "LicenseRef-Wintun-Prebuilt"
        checksums = @([ordered]@{ algorithm = "SHA256"; checksumValue = $wintunPin.innerDllSha256 })
    },
    [ordered]@{
        name = "lucide-icons"; SPDXID = "SPDXRef-Package-lucide-icons"
        versionInfo = "NOASSERTION"; downloadLocation = "https://lucide.dev"
        filesAnalyzed = $false; licenseConcluded = "ISC AND MIT"
        checksums = @([ordered]@{
            algorithm = "SHA256"
            checksumValue = (Get-FileHash "release/licenses/LUCIDE-LICENSE.txt" -Algorithm SHA256).Hash.ToLowerInvariant()
        })
    },
    [ordered]@{
        name = "noto-sans-sc"; SPDXID = "SPDXRef-Package-noto-sans-sc"
        versionInfo = "NOASSERTION"; downloadLocation = "https://github.com/notofonts/noto-cjk"
        filesAnalyzed = $false; licenseConcluded = "OFL-1.1"
        checksums = @([ordered]@{
            algorithm = "SHA256"
            checksumValue = (Get-FileHash "app/src/desktopMain/resources/font/NotoSansSC-VF.ttf" -Algorithm SHA256).Hash.ToLowerInvariant()
        })
    }
)
if (Test-Path $helperExe) {
    $packages += [ordered]@{
        name = "flylink-engine"; SPDXID = "SPDXRef-Package-flylink-engine"
        versionInfo = "unified-integration"; downloadLocation = "NOASSERTION"
        filesAnalyzed = $false; licenseConcluded = "NOASSERTION"
        checksums = @([ordered]@{
            algorithm = "SHA256"
            checksumValue = (Get-FileHash $helperExe -Algorithm SHA256).Hash.ToLowerInvariant()
        })
    }
}
$sbom = [ordered]@{
    spdxVersion = "SPDX-2.3"; dataLicense = "CC0-1.0"
    SPDXID = "SPDXRef-DOCUMENT"; name = "flylink-desktop-engine-sbom"
    documentNamespace = "https://flinkvpn.com/spdx/flylink-desktop-engine-$([guid]::NewGuid().ToString('N'))"
    creationInfo = [ordered]@{
        created = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
        creators = @("Tool: flylink Stage-Engine.ps1")
    }
    packages = $packages
    hasExtractedLicensingInfos = @(
        [ordered]@{
            licenseId = "LicenseRef-Wintun-Prebuilt"
            extractedText = "Wintun Prebuilt Binaries License; full text in Wintun-LICENSE.txt"
            name = "Wintun Prebuilt Binaries License"
        }
    )
}
$sbomPath = Join-Path $licensesDir "sbom.spdx.json"
$sbom | ConvertTo-Json -Depth 8 |
    Set-Content -LiteralPath $sbomPath -Encoding UTF8
# Validate what was just written: re-parse and check the contract so
# a malformed SBOM fails staging, not the user.
$parsed = Get-Content -LiteralPath $sbomPath -Raw | ConvertFrom-Json
if ($parsed.spdxVersion -ne "SPDX-2.3") { throw "sbom spdxVersion mismatch" }
$sbomNames = @($parsed.packages | ForEach-Object { $_.name })
foreach ($want in @("mihomo", "wintun", "lucide-icons", "noto-sans-sc")) {
    if ($sbomNames -notcontains $want) { throw "sbom package missing: $want" }
}
foreach ($pkg in $parsed.packages) {
    foreach ($sum in $pkg.checksums) {
        if ($sum.checksumValue -notmatch '^[0-9a-f]{64}$') {
            throw "sbom checksum malformed: $($pkg.name)"
        }
    }
}
Write-Host "SBOM-OK sbom.spdx.json packages=$($sbomNames -join ',')"
Write-Host "STAGE-ENGINE-OK: mihomo.exe + wintun.dll pinned, licenses + sbom.spdx.json staged"
