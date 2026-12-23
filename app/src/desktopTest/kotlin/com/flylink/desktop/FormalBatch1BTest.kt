package com.flylink.desktop

import androidx.compose.ui.graphics.Color
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Formal batch 1B guards: real GitHub releases update check
 * (newer / latest / no release yet / failure — never a fake
 * "latest", never auto-download) and theme system/light/dark
 * (persisted, OS-detected, dark tokens swap without touching
 * the shipped true-black light palette).
 */
class FormalBatch1BTest {

    @Test
    fun versionCompareHandlesTagsAndPadding() {
        assertTrue(compareVersions("v0.2.0", "0.1.0") > 0)
        assertTrue(compareVersions("0.1.0", "0.2.0") < 0)
        assertEquals(0, compareVersions("v0.1.0", "0.1"))
        assertEquals(0, compareVersions("0.1.0", "0.1.0"))
        assertTrue(compareVersions("1.0.0", "0.9.9") > 0)
        assertTrue(compareVersions("0.1.1-beta", "0.1.0") > 0)
    }

    @Test
    fun tagResultIsHonest() {
        val available = updateResultForTag(
            "0.1.0", "v0.2.0",
            "https://github.com/gccltd/flylink-desktop/releases/tag/v0.2.0",
        )
        assertEquals(
            UpdateCheckResult.Available(
                "0.2.0",
                "https://github.com/gccltd/flylink-desktop/releases/tag/v0.2.0",
            ),
            available,
        )
        assertEquals(
            UpdateCheckResult.UpToDate,
            updateResultForTag("0.1.0", "v0.1.0", null),
        )
        assertTrue(
            updateResultForTag("0.1.0", null, null)
                is UpdateCheckResult.Failed,
        )
    }

    @Test
    fun checkerMapsHttpOutcomesWithoutFakingLatest() = runBlocking {
        fun checker(fetch: suspend () -> Pair<Int, String>) =
            UpdateChecker(currentVersion = "0.1.0", fetch = fetch)
        // No release published yet: GitHub answers 404.
        assertEquals(
            UpdateCheckResult.NoRelease,
            checker { 404 to """{"message":"Not Found"}""" }.check(),
        )
        assertEquals(
            UpdateCheckResult.Available(
                "0.3.0",
                "https://github.com/gccltd/flylink-desktop/releases/tag/v0.3.0",
            ),
            checker {
                200 to """{"tag_name":"v0.3.0","html_url":"https://github.com/gccltd/flylink-desktop/releases/tag/v0.3.0"}"""
            }.check(),
        )
        assertEquals(
            UpdateCheckResult.UpToDate,
            checker { 200 to """{"tag_name":"v0.1.0"}""" }.check(),
        )
        assertTrue(
            checker { 500 to "boom" }.check()
                is UpdateCheckResult.Failed,
        )
        assertTrue(
            checker { throw RuntimeException("offline") }.check()
                is UpdateCheckResult.Failed,
        )
    }

    @Test
    fun themeResolutionAndFieldChange() {
        assertTrue(UiTheme.System.resolvesDark(systemDark = true))
        assertFalse(UiTheme.System.resolvesDark(systemDark = false))
        assertFalse(UiTheme.Light.resolvesDark(systemDark = true))
        assertTrue(UiTheme.Dark.resolvesDark(systemDark = false))
        assertEquals(UiTheme.System, UiSettings().theme)
        assertEquals(
            SettingsField.Theme,
            settingsFieldChanged(
                UiSettings(),
                UiSettings(theme = UiTheme.Dark),
            ),
        )
    }

    @Test
    fun themePersistsAndCorruptValueFallsBackToSystem() {
        val dir = Files.createTempDirectory("flylink-theme-test").toFile()
        try {
            val file = File(dir, "settings.properties")
            for (theme in UiTheme.entries) {
                assertTrue(SettingsStore(file).save(UiSettings(theme = theme)))
                assertEquals(theme, SettingsStore(file).load().theme)
            }
            file.writeText("theme=purple\n")
            assertEquals(UiTheme.System, SettingsStore(file).load().theme)
            assertTrue(
                SettingsStore(file)
                    .save(UiSettings(autoUpdateCheck = false)),
            )
            assertFalse(SettingsStore(file).load().autoUpdateCheck)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun systemDarkDetectionPerOs() {
        // Windows AppsUseLightTheme: 0 dark, 1 light, missing light.
        assertTrue(
            detectSystemDark(
                osName = "Windows 11", env = emptyMap(),
                registryValue = { _, name ->
                    if (name == "AppsUseLightTheme") "0x0" else null
                },
                commandOutput = { null },
            ),
        )
        assertFalse(
            detectSystemDark(
                osName = "Windows 11", env = emptyMap(),
                registryValue = { _, _ -> "0x1" },
                commandOutput = { null },
            ),
        )
        assertFalse(
            detectSystemDark(
                osName = "Windows 11", env = emptyMap(),
                registryValue = { _, _ -> null },
                commandOutput = { null },
            ),
        )
        // macOS AppleInterfaceStyle.
        assertTrue(
            detectSystemDark(
                osName = "Mac OS X", env = emptyMap(),
                registryValue = { _, _ -> null },
                commandOutput = { "Dark\n" },
            ),
        )
        assertFalse(
            detectSystemDark(
                osName = "Mac OS X", env = emptyMap(),
                registryValue = { _, _ -> null },
                commandOutput = { null },
            ),
        )
        // Linux GNOME color-scheme, then gtk-theme fallback.
        assertTrue(
            detectSystemDark(
                osName = "Linux", env = emptyMap(),
                registryValue = { _, _ -> null },
                commandOutput = { cmd ->
                    if ("color-scheme" in cmd) "'prefer-dark'" else null
                },
            ),
        )
        assertTrue(
            detectSystemDark(
                osName = "Linux", env = emptyMap(),
                registryValue = { _, _ -> null },
                commandOutput = { cmd ->
                    if ("gtk-theme" in cmd) "'Yaru-dark'" else null
                },
            ),
        )
        assertFalse(
            detectSystemDark(
                osName = "Linux", env = emptyMap(),
                registryValue = { _, _ -> null },
                commandOutput = { "'prefer-light'" },
            ),
        )
        // Acceptance override wins on every OS.
        assertTrue(
            detectSystemDark(
                osName = "Windows 11",
                env = mapOf("FLYLINK_THEME" to "dark"),
                registryValue = { _, _ -> "0x1" },
                commandOutput = { null },
            ),
        )
    }

    @Test
    fun darkTokensSwapAndLightStaysTrueBlack() {
        try {
            FlinkColors.applyDark(false)
            assertEquals(Color(0xFF111111), FlinkColors.Ink)
            assertEquals(Color(0xFF222222), FlinkColors.Secondary)
            assertEquals(Color.White, FlinkColors.Surface)
            assertEquals(Color(0xFFF2F6FC), FlinkColors.PageBg)
            assertEquals(Color(0xFF111111), FlinkType.Body.color)

            FlinkColors.applyDark(true)
            assertTrue(FlinkColors.isDark)
            assertEquals(Color(0xFFF2F6FC), FlinkColors.Ink)
            assertEquals(Color(0xFF111C2E), FlinkColors.Surface)
            assertEquals(Color(0xFF0B1220), FlinkColors.PageBg)
            // Type tokens follow the palette, not a captured black.
            assertEquals(FlinkColors.Ink, FlinkType.Body.color)
            // Brand/status identity survives both themes.
            assertEquals(Color(0xFF155CFF), FlinkColors.Brand)
            assertEquals(Color(0xFF0BB07B), FlinkColors.Connected)
        } finally {
            FlinkColors.applyDark(false)
        }
        assertEquals(Color(0xFF111111), FlinkColors.Ink)
    }

    @Test
    fun msiAssetParsedWithDigestAndSize() {
        val body = """
            {"tag_name":"v0.3.0","html_url":"https://example.invalid/r",
             "assets":[
              {"name":"notes.txt","size":10,
               "browser_download_url":"https://example.invalid/notes.txt"},
              {"name":"FlyLink-0.3.0.msi","size":12345,
               "digest":"sha256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
               "browser_download_url":"https://example.invalid/FlyLink-0.3.0.msi"}]}
        """.trimIndent()
        val asset = parseMsiAsset(body)
        assertEquals("FlyLink-0.3.0.msi", asset?.name)
        assertEquals(
            "https://example.invalid/FlyLink-0.3.0.msi",
            asset?.downloadUrl,
        )
        assertEquals("a".repeat(64), asset?.sha256)
        assertEquals(12345L, asset?.sizeBytes)
        assertEquals(null, parseMsiAsset("""{"assets":[]}"""))
    }

    @Test
    fun installerVerifiesDigestAndSignatureBeforeLaunch() = runBlocking {
        val dir = Files.createTempDirectory("flylink-update-test").toFile()
        try {
            val payload = "fake-msi-bytes".toByteArray()
            val digest = java.security.MessageDigest
                .getInstance("SHA-256").digest(payload)
                .joinToString("") { "%02x".format(it) }
            fun available(sha: String?) = UpdateCheckResult.Available(
                "0.3.0", "https://example.invalid/r",
                UpdateAsset(
                    "FlyLink-0.3.0.msi",
                    "https://example.invalid/FlyLink-0.3.0.msi",
                    sha, payload.size.toLong(),
                ),
            )
            var launched = 0
            fun installer(info: SignatureInfo?) = UpdateInstaller(
                osName = "Windows 11",
                tempDir = dir,
                download = { _, target, _, _ -> target.writeBytes(payload) },
                signatureInfo = { info },
                launch = { launched++ },
            )
            val pinned = TrustedSignerThumbprints.single()
            // Formal CA signature (Valid) passes with any signer.
            assertEquals(
                UpdateInstallResult.Launched,
                installer(SignatureInfo("Valid", "A".repeat(40)))
                    .downloadVerifyAndLaunch(available(digest)),
            )
            assertEquals(1, launched)
            // Self-signed release (Yi 2026-12-23 fingerprint
            // whitelist): NotTrusted passes ONLY with the pinned
            // signer thumbprint, case/space-insensitively.
            assertEquals(
                UpdateInstallResult.Launched,
                installer(
                    SignatureInfo(
                        "NotTrusted",
                        pinned.lowercase().chunked(4).joinToString(" "),
                    ),
                ).downloadVerifyAndLaunch(available(digest)),
            )
            assertEquals(2, launched)
            // NotTrusted with any other signer: refuse + delete.
            assertTrue(
                installer(SignatureInfo("NotTrusted", "B".repeat(40)))
                    .downloadVerifyAndLaunch(available(digest))
                    is UpdateInstallResult.Failed,
            )
            assertEquals(2, launched)
            assertFalse(File(dir, "FlyLink-0.3.0.msi").exists())
            // Tampered after signing: HashMismatch refuses even
            // with the pinned thumbprint.
            assertTrue(
                installer(SignatureInfo("HashMismatch", pinned))
                    .downloadVerifyAndLaunch(available(digest))
                    is UpdateInstallResult.Failed,
            )
            assertEquals(2, launched)
            assertFalse(File(dir, "FlyLink-0.3.0.msi").exists())
            // Unsigned / unreadable signature: refuse.
            for (info in listOf(
                SignatureInfo("NotSigned", null),
                SignatureInfo("NotSigned", pinned),
                SignatureInfo("Incompatible", pinned),
                SignatureInfo(null, pinned),
                null,
            )) {
                assertTrue(
                    installer(info)
                        .downloadVerifyAndLaunch(available(digest))
                        is UpdateInstallResult.Failed,
                )
            }
            assertEquals(2, launched)
            // Digest mismatch: refuse, delete, never launch.
            assertTrue(
                installer(SignatureInfo("Valid", pinned))
                    .downloadVerifyAndLaunch(available("b".repeat(64)))
                    is UpdateInstallResult.Failed,
            )
            assertEquals(2, launched)
            assertFalse(File(dir, "FlyLink-0.3.0.msi").exists())
            // No published digest: refuse.
            assertTrue(
                installer(SignatureInfo("Valid", pinned))
                    .downloadVerifyAndLaunch(available(null))
                    is UpdateInstallResult.Failed,
            )
            assertEquals(2, launched)
            // Non-Windows cannot verify an MSI signature: refuse.
            val linux = UpdateInstaller(
                osName = "Linux", tempDir = dir,
                download = { _, target, _, _ -> target.writeBytes(payload) },
                signatureInfo = { SignatureInfo("Valid", pinned) },
                launch = { launched++ },
            )
            assertTrue(
                linux.downloadVerifyAndLaunch(available(digest))
                    is UpdateInstallResult.Failed,
            )
            assertEquals(2, launched)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun signatureDualAcceptDecision() {
        val pinned = TrustedSignerThumbprints.single()
        // Formal OV path: Valid accepts any signer.
        assertTrue(signatureAccepted(SignatureInfo("Valid", "C".repeat(40))))
        assertTrue(signatureAccepted(SignatureInfo("valid", null)))
        // Whitelist path: untrusted-chain status + pinned
        // thumbprint only. The real self-signed MSI reports
        // UnknownError on the CI runner (measured PR #76), not
        // NotTrusted, so both statuses must pass with the pin
        // and neither passes with any other signer.
        assertTrue(signatureAccepted(SignatureInfo("NotTrusted", pinned)))
        assertTrue(
            signatureAccepted(
                SignatureInfo("NotTrusted", pinned.lowercase()),
            ),
        )
        assertFalse(
            signatureAccepted(
                SignatureInfo("NotTrusted", "D".repeat(40)),
            ),
        )
        assertFalse(signatureAccepted(SignatureInfo("NotTrusted", null)))
        assertFalse(signatureAccepted(SignatureInfo("NotTrusted", "")))
        assertTrue(signatureAccepted(SignatureInfo("UnknownError", pinned)))
        assertFalse(
            signatureAccepted(
                SignatureInfo("UnknownError", "D".repeat(40)),
            ),
        )
        assertFalse(signatureAccepted(SignatureInfo("UnknownError", null)))
        // Tampered / unsigned / unreadable never pass, pinned or not.
        assertFalse(signatureAccepted(SignatureInfo("HashMismatch", pinned)))
        assertFalse(signatureAccepted(SignatureInfo("NotSigned", pinned)))
        assertFalse(signatureAccepted(SignatureInfo("Incompatible", pinned)))
        assertFalse(signatureAccepted(SignatureInfo(null, pinned)))
        assertFalse(signatureAccepted(null))
        // The pinned set is exactly the self-signed cert CI signs
        // with (public fingerprint, expires 2029-12-19).
        assertEquals(
            setOf("DD8FF7A83D71D59C9BB393DF0596D550AF157BFB"),
            TrustedSignerThumbprints,
        )
    }

    @Test
    fun signatureParseToleratesClixmlProgressPollution() {
        // Yi 2026-12-23 real-machine shape: PowerShell first
        // module use serializes a progress record as CLIXML
        // ("Preparing modules for first use"); merged streams
        // made that blob the parsed status and a valid pinned
        // signature was refused, raw XML shown to the user.
        val pinned = TrustedSignerThumbprints.single()
        val clixml = "<Objs Version=\"1.1.0.1\" " +
            "xmlns=\"http://schemas.microsoft.com/powershell/" +
            "2004/04\"><Obj S=\"progress\" RefId=\"0\">" +
            "<TN RefId=\"0\"><T>System.Management.Automation." +
            "PSCustomObject</T><T>System.Object</T></TN><MS>" +
            "<I64 N=\"SourceId\">1</I64><PR N=\"Record\"><AV>" +
            "Preparing modules for first use.</AV><AI>0</AI>" +
            "<Nil /><PI>-1</PI></PR></MS></Obj></Objs>"
        // Marker after CLIXML, and CLIXML after marker: both
        // must parse and pass dual-accept with the pin.
        for (output in listOf(
            clixml + "\r\nFLINK-SIG:UnknownError|$pinned\r\n",
            "FLINK-SIG:NotTrusted|$pinned\r\n" + clixml,
            clixml + "FLINK-SIG:Valid|" + "C".repeat(40),
            // Legacy bare line amid junk lines.
            "junk line\r\nUnknownError|$pinned\r\n" + clixml,
        )) {
            val info = parseSignatureInfoOutput(output)
            assertTrue(
                signatureAccepted(info),
                "polluted output must still verify: $info",
            )
        }
        // Refusals stay refusals even with pollution present.
        assertFalse(
            signatureAccepted(
                parseSignatureInfoOutput(
                    clixml + "\nFLINK-SIG:HashMismatch|$pinned",
                ),
            ),
        )
        assertFalse(
            signatureAccepted(
                parseSignatureInfoOutput(
                    "FLINK-SIG:NotSigned|\n" + clixml,
                ),
            ),
        )
        assertFalse(
            signatureAccepted(
                parseSignatureInfoOutput(
                    clixml + "\nFLINK-SIG:UnknownError|" +
                        "D".repeat(40),
                ),
            ),
        )
        // CLIXML alone / empty output: unreadable, refused.
        assertEquals(null, parseSignatureInfoOutput(clixml))
        assertEquals(null, parseSignatureInfoOutput(""))
        // Failure text is plain language: no raw XML, no
        // status blob, no thumbprint echoed to the user.
        for (info in listOf(
            SignatureInfo(clixml, pinned),
            SignatureInfo("HashMismatch", pinned),
            SignatureInfo("NotSigned", null),
            null,
        )) {
            val message = signatureFailureMessage(info)
            assertTrue("签名校验未通过" in message)
            assertFalse("<Objs" in message)
            assertFalse(pinned in message)
        }
        // Source guards: progress suppressed at the source,
        // marker line printed, stderr separated/discarded.
        val checker = mainSource("UpdateChecker.kt")
        assertTrue("ProgressPreference" in checker)
        assertTrue("SilentlyContinue" in checker)
        assertTrue("FLINK-SIG:" in checker)
        assertTrue("parseSignatureInfoOutput" in checker)
        assertTrue("Redirect.DISCARD" in checker)
    }

    @Test
    fun updateCheckReallyTargetsGithubReleasesAndVerifiesBeforeInstall() {
        val checker = mainSource("UpdateChecker.kt")
        assertTrue(
            "api.github.com/repos/gccltd/flylink-desktop/releases/latest"
                in checker,
        )
        // Verification order: digest and signature checks both
        // precede the installer launch in source.
        val digestAt = checker.indexOf("SHA-256 与发布摘要不一致")
        val signatureAt = checker.indexOf("签名校验未通过")
        val launchAt = checker.indexOf("launch(target)")
        assertTrue(digestAt in 0 until launchAt, "digest before launch")
        assertTrue(signatureAt in 0 until launchAt, "signature before launch")
        assertTrue("Get-AuthenticodeSignature" in checker)
        assertTrue("msiexec.exe" in checker)
        // Elevated launch (Yi 2026-12-23, verified-then-nothing
        // installed): perMachine MSI must go through RunAs UAC
        // with visible progress + log, never a bare msiexec.
        assertTrue("-Verb RunAs" in checker)
        assertTrue("/passive" in checker)
        assertTrue("flinkvpn-update-install.log" in checker)
        assertTrue("MSI-LAUNCHED" in checker)
        // No console flash + no verify hang (Yi 2026-12-23):
        // PowerShell runs CREATE_NO_WINDOW, output to file,
        // wait-then-read; download streams with progress,
        // 30s stall timeout and Windows system proxy.
        assertTrue("CREATE_NO_WINDOW" in checker)
        // No double-launch after ShellExecute accepted runas
        // (Yi 2026-12-23 v0.1.8): wait for UAC/log, resume
        // truncated downloads, visible failure reason.
        assertFalse("ProcessBuilder(\"msiexec" in checker)
        assertTrue("180_000" in checker)
        assertTrue("Range" in checker)
        assertTrue("UpdateStage.Verifying" in checker)
        assertTrue("UpdateStage.Launching" in checker)
        assertTrue("runPlainPowerShell" in checker)
        assertFalse("readText()" in checker.substringBefore("runHiddenPowerShell"))
        assertTrue("UpdateDownloadProgress" in checker)
        assertTrue("readTimeout = 30_000" in checker)
        assertTrue("windowsSystemProxy" in checker)
        assertEquals(
            7897,
            (parseProxyServer("127.0.0.1:7897")?.address()
                as? java.net.InetSocketAddress)?.port,
        )
        assertEquals(
            10809,
            (parseProxyServer("http=127.0.0.1:10809;https=127.0.0.1:10809")
                ?.address() as? java.net.InetSocketAddress)?.port,
        )
        assertEquals(null, parseProxyServer(""))
        assertEquals(null, parseProxyServer("no-port"))
        // Dual-accept (Yi 2026-12-23): pinned self-signed signer
        // thumbprint in the app must be the exact thumbprint CI
        // asserts after signing, or the whitelist would never
        // match a real release MSI.
        val pinned = TrustedSignerThumbprints.single()
        assertTrue(pinned in checker, "pinned thumbprint missing")
        assertTrue("NotTrusted" in checker)
        assertTrue("HashMismatch" in checker)
        assertTrue("SignerCertificate.Thumbprint" in checker)
        val app = mainSource("App.kt")
        // Settings offers all three theme choices.
        for (label in listOf("跟随系统", "浅色", "深色")) {
            assertTrue(label in app, "theme option missing: $label")
        }
        assertFalse("当前版本只有浅色主题" in app)
        assertFalse("更新通过安装包发布，请从官网下载最新版" in app)
        // Capsule download button (Yi 2026-12-23): hairline
        // gradient capsule, true-black label with the version;
        // no new version reads 已是最新.
        assertTrue("下载更新 v\${result.version}" in app)
        assertTrue("fun UpdateDownloadCapsule" in app)
        assertTrue("RoundedCornerShape(999.dp)" in app)
        assertTrue("已是最新" in app)
        assertTrue("关于/检查更新" in app)
        assertTrue("更新未安装" in app)
        assertTrue("校验签名中" in app)
        assertTrue("启动安装中" in app)
        assertTrue("发现新版本 v" in app)
        // Daily auto-check is a secondary small switch below the
        // capsule main action, never a replacement for it.
        assertTrue(UiSettings().autoUpdateCheck)
        val capsuleAt = app.indexOf("下载更新 v")
        val switchAt = app.indexOf("每日自动检查")
        assertTrue(capsuleAt in 0 until switchAt, "capsule before switch")
        assertEquals(
            SettingsField.AutoUpdateCheck,
            settingsFieldChanged(
                UiSettings(),
                UiSettings(autoUpdateCheck = false),
            ),
        )
    }

    private fun mainSource(name: String): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            for (base in listOf(File(dir, "app/src"), File(dir, "src"))) {
                if (File(base, "commonMain").isDirectory) {
                    val found = listOf("commonMain", "desktopMain")
                        .map { File(base, it) }
                        .filter { it.isDirectory }
                        .flatMap { it.walkTopDown() }
                        .firstOrNull { it.name == name }
                    if (found != null) return found.readText()
                }
            }
            dir = dir.parentFile
        }
        error("could not locate $name")
    }
}
