# POC-SHARED-KMP-01 — jvmSharedMain 隔离验证

最小 Gradle 工程，验证在既有基线下（Kotlin 2.3.10 / AGP 9.2.0 /
compileSdk 36 / Java 17 / Gradle 9.4.1）一个 Kotlin Multiplatform
`:shared` 模块能否用中间源集 `jvmSharedMain` 同时供 Android 与桌面
JVM 两端继承，且共享测试双端可跑。

## 结构

- `settings.gradle.kts` / 根 `build.gradle.kts`：插件版本锁定
  （`org.jetbrains.kotlin.multiplatform` 2.3.10、
  `com.android.kotlin.multiplatform.library` 9.2.0，AGP 9 下 KMP
  模块必须用后者，不能再用 `com.android.library`）。
- `shared/build.gradle.kts`：`android { compileSdk=36; minSdk=26;
  withHostTest{} }` + `jvm("desktop")`，`jvmToolchain(17)`，
  两端 `jvmTarget=JVM_17`。
  源集图：`commonMain ← jvmSharedMain ← {androidMain, desktopMain}`，
  测试图：`commonTest ← jvmSharedTest ← {androidHostTest, desktopTest}`。
- 证明点设计：
  - `commonMain` 声明 `expect fun platformLabel()`，唯一 `actual`
    在 `jvmSharedMain`——任一端没继承到中间源集，编译即报缺 actual。
  - `jvmSharedMain` 用 `java.*`（MessageDigest/StandardCharsets）与
    JVM-only 依赖 OkHttp 4.12.0（与现有 Android 应用同版本），
    commonMain 看不到这些。
  - `androidMain` 引用 `android.os.Build`（仅编译期，host 测试不调用）；
    `desktopMain` 用 `java.io.File`。
  - `jvmSharedTest`（含 SHA-256 已知向量、OkHttp 可见性）须在
    `desktopTest` 与 `testAndroidHostTest` 双端都跑。

## 工具链（隔离，不动系统与 Android 仓）

VM 无 Java。工具装在 `../tools/`（与本目录同级）：
Temurin JDK 17、Gradle 9.4.1、Android SDK（platform 36 +
build-tools 36.0.0），下载包与校验和见 `evidence/01-downloads.log`。
`GRADLE_USER_HOME` 亦隔离在 `../tools/gradle-user-home`。

## 运行

```bash
./run-poc.sh :shared:pocSourceSetGraph
./run-poc.sh :shared:compileCommonMainKotlinMetadata :shared:compileAndroidMain :shared:compileKotlinDesktop
./run-poc.sh :shared:desktopTest :shared:testAndroidHostTest
./run-poc.sh :shared:dependencies --configuration desktopCompileClasspath
./run-poc.sh :shared:dependencies --configuration androidCompileClasspath
```

证据日志在 `evidence/`，结论见 `evidence/REPORT.md`。
