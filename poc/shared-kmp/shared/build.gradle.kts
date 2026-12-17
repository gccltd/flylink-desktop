import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    // AGP 9: KMP modules must use the Android-KMP library plugin;
    // com.android.library / com.android.application cannot combine with KMP.
    id("com.android.kotlin.multiplatform.library")
}

kotlin {
    jvmToolchain(17)

    // AGP 9.2: the androidLibrary {} block is deprecated in favour of
    // android {} (script compilation fails on the old name in this baseline).
    android {
        namespace = "poc.shared"
        compileSdk = 36
        minSdk = 26
        // Opt-in: creates androidHostTest source set + testAndroidHostTest task,
        // which includes commonTest (and, below, jvmSharedTest) sources.
        withHostTest { }
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    jvm("desktop") {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    applyDefaultHierarchyTemplate()

    sourceSets {
        val commonMain by getting

        // Intermediate source set shared by Android + desktop JVM only.
        // The default hierarchy template does not create this grouping,
        // so it is wired explicitly: jvmSharedMain -> commonMain,
        // androidMain/desktopMain -> jvmSharedMain.
        val jvmSharedMain by creating {
            dependsOn(commonMain)
            dependencies {
                // Pure-JVM dependency declared once here; both leaf targets
                // must see it (verified via dependency trees). Version matches
                // the existing Android app dependency.
                implementation("com.squareup.okhttp3:okhttp:4.12.0")
            }
        }

        val androidMain by getting {
            dependsOn(jvmSharedMain)
        }

        val desktopMain by getting {
            dependsOn(jvmSharedMain)
        }

        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }

        // Shared JVM-side tests, inherited by both test compilations.
        val jvmSharedTest by creating {
            dependsOn(commonTest)
        }

        val androidHostTest by getting {
            dependsOn(jvmSharedTest)
        }

        val desktopTest by getting {
            dependsOn(jvmSharedTest)
        }
    }
}

// Evidence helper: print the resolved source-set graph and compilations.
tasks.register("pocSourceSetGraph") {
    group = "poc"
    description = "Prints Kotlin source sets, their dependsOn edges and compilations."
    doLast {
        val kotlinExt = project.extensions.getByType(
            org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension::class.java
        )
        println("== source sets (name -> dependsOn) ==")
        kotlinExt.sourceSets.sortedBy { it.name }.forEach { ss ->
            val parents = ss.dependsOn.map { it.name }.sorted()
            println("${ss.name} -> $parents  kotlinSrcDirs=${ss.kotlin.srcDirs}")
        }
        println("== targets / compilations ==")
        kotlinExt.targets.sortedBy { it.name }.forEach { target ->
            target.compilations.sortedBy { it.name }.forEach { compilation ->
                val sets = compilation.allKotlinSourceSets.map { it.name }.sorted()
                println("${target.name}/${compilation.name} sourceSets=$sets")
            }
        }
    }
}
