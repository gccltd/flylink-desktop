# POC-SHARED-CMP-01 — Compose Multiplatform 兼容性隔离验证

最小 Gradle 工程，验证在既有基线下（Kotlin 2.3.10 / AGP 9.2.0 /
compileSdk 36 / Java 17 / Gradle 9.4.1）Compose Multiplatform 能否
让同一份 commonMain `@Composable` 同时编译到 Android 与桌面 JVM，
且桌面端在本机 Linux 上能无头渲染（Skiko 软件渲染）。

## 结构

- 根 `build.gradle.kts`：插件版本锁定（Kotlin Multiplatform +
  Compose Compiler 均为 2.3.10，`org.jetbrains.compose` 1.11.1，
  `com.android.kotlin.multiplatform.library` 9.2.0）。
- `shared/build.gradle.kts`：`android { compileSdk=36; minSdk=26;
  withHostTest{} }` + `jvm("desktop")`，`jvmToolchain(17)`。
  CMP 1.11 起 `compose.*` 依赖访问器已废弃为错误，坐标直写
  （material3 用其独立版本 1.11.0-alpha07）。
- `commonMain/App.kt`：共享屏 `FlyLinkPocApp`（Material3、状态、
  LazyColumn、semantics）+ `expect fun platformLabel()`；
  Android/desktop 各自 `actual`，桌面另有 `Window` 入口 `Main.kt`，
  Android 侧带 `@Preview`。
- 测试：`commonTest` 双端跑；`desktopTest` 用 `ImageComposeScene`
  无头渲染出 PNG 并断言非空白像素；`androidHostTest` 验标签形状。

## 工具链（隔离，不动系统与 Android 仓）

复用 `../tools/`：Temurin JDK 17、Gradle 9.4.1、Android SDK
（platform 36 + build-tools 36.0.0），`GRADLE_USER_HOME` 亦隔离。
代理/truststore/IPv4 的坑与 KMP POC 相同，见 `run-poc.sh` 注释。

## 运行

```bash
./run-poc.sh :shared:compileAndroidMain :shared:compileKotlinDesktop
./run-poc.sh :shared:desktopTest :shared:testAndroidHostTest
./run-poc.sh :shared:assemble
```

证据日志在 `evidence/`，结论见 `evidence/REPORT.md`。
Windows/macOS 桌面无法在本机实跑，报告中如实标注未验证。
