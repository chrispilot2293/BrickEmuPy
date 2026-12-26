import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.chaquo.python")
}

val repoRoot = rootProject.projectDir.parentFile
val appDir = File(rootProject.projectDir, "app")
val generatedPyDir = layout.buildDirectory.dir("wear_brickemupy_py")
val generatedAssetsDir = layout.buildDirectory.dir("wear_brickemupy_assets")

val syncWearPython by tasks.registering(Sync::class) {
    into(generatedPyDir)
    from(File(repoRoot, "cores")) {
        into("cores")
        exclude("**/__pycache__/**", "**/*.pyc")
    }
    from(File(repoRoot, "peripherals")) {
        into("peripherals")
        exclude("**/__pycache__/**", "**/*.pyc")
    }
    from(File(repoRoot, "interconnect.py"))
    from(File(appDir, "src/main/python")) {
        include("android_emulator.py", "clock_sync.py")
    }
}

// Bundle two lightweight iconic starter games so the Wear OS app works standalone too;
// all other ROMs + states sync seamlessly from the paired Android phone over Wearable ChannelClient.
val syncWearStarterAssets by tasks.registering(Sync::class) {
    into(generatedAssetsDir.map { it.dir("starter_bricks") })
    from(File(repoRoot, "assets")) {
        include(
            "E23PlusMarkII96in1.brick", "E23PlusMarkII96in1.svg", "E23PlusMarkII96in1.bin", "E23PlusMarkII96in1.srom",
            "Keychain55in1.brick", "Keychain55in1.svg", "Keychain55in1.bin", "Keychain55in1.srom"
        )
    }
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

fun signingProp(propKey: String, envKey: String, defaultVal: String = ""): String {
    return keystoreProps.getProperty(propKey)
        ?: System.getenv(envKey)
        ?: defaultVal
}

fun resolveWearBuildPython(): List<String> {
    val override = providers.gradleProperty("chaquopyWearBuildPython").orNull
        ?: System.getenv("BRICKEMU_WEAR_BUILD_PYTHON")
    if (!override.isNullOrBlank()) {
        return override.split(" ").filter { it.isNotBlank() }
    }
    val isWindows = System.getProperty("os.name").lowercase().contains("win")
    if (isWindows) {
        val candidates = listOf(
            File(System.getenv("LOCALAPPDATA") ?: "", "Programs/Python/Python310/python.exe"),
            File("C:/Python310/python.exe"),
            File("C:/Program Files/Python310/python.exe")
        )
        candidates.firstOrNull { it.exists() }?.let { return listOf(it.absolutePath) }
        return listOf("py", "-3.10")
    } else {
        val candidates = listOf(
            "/opt/pyenv/versions/3.10.22/bin/python3.10",
            "/usr/bin/python3.10",
            "/usr/local/bin/python3.10",
            "/opt/pyenv/shims/python3.10"
        )
        candidates.firstOrNull { File(it).exists() }?.let { return listOf(it) }
        return listOf("python3.10")
    }
}

android {
    namespace = "com.brickemupy.wear"
    compileSdk = 36

    defaultConfig {
        // MUST match :app applicationId so Wearable Data Layer & companion auto-install link seamlessly
        applicationId = "com.brickemupy.android"
        minSdk = 28
        targetSdk = 34
        versionCode = 19
        versionName = "3.1.0"

        ndk {
            // Python 3.10 on Chaquopy 17.2.0 supports both 32-bit and 64-bit Wear OS watches!
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            val storePath = signingProp("storeFile", "BRICKEMU_KEYSTORE_PATH", "signing/brickemupy-release.jks")
            val resolvedFile = rootProject.file(storePath)
            if (resolvedFile.exists()) {
                storeFile = resolvedFile
                storePassword = signingProp("storePassword", "BRICKEMU_KEYSTORE_PASSWORD", "brickemupy2026")
                keyAlias = signingProp("keyAlias", "BRICKEMU_KEY_ALIAS", "brickemupy")
                keyPassword = signingProp("keyPassword", "BRICKEMU_KEY_PASSWORD", "brickemupy2026")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val relSigning = signingConfigs.getByName("release")
            signingConfig = if (relSigning.storeFile != null) relSigning else signingConfigs.getByName("debug")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(generatedAssetsDir)
            java.srcDirs(
                "src/main/java",
                File(appDir, "src/main/java/com/brickemupy/android/cores"),
                File(appDir, "src/main/java/com/brickemupy/android/emulation"),
                File(appDir, "src/main/java/com/brickemupy/android/model"),
                File(appDir, "src/main/java/com/brickemupy/android/renderer")
            )
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        dex {
            useLegacyPackaging = true
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

chaquopy {
    defaultConfig {
        version = "3.10"
        val pyCmd = resolveWearBuildPython()
        buildPython(*pyCmd.toTypedArray())
    }
    sourceSets {
        getByName("main") {
            srcDir(generatedPyDir)
        }
    }
}

tasks.named("preBuild") {
    dependsOn(syncWearPython, syncWearStarterAssets)
}

tasks.configureEach {
    if (name.contains("Python", ignoreCase = true) || name.contains("Assets", ignoreCase = true)) {
        if (name != "syncWearPython" && name != "syncWearStarterAssets") {
            dependsOn(syncWearPython, syncWearStarterAssets)
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.09.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")

    implementation("androidx.wear.compose:compose-material3:1.5.6")
    implementation("androidx.wear.compose:compose-foundation:1.5.6")
    implementation("androidx.wear:wear:1.3.0")
    implementation("androidx.wear.watchface:watchface-complications-data-source-ktx:1.2.1")

    implementation("com.google.android.gms:play-services-wearable:19.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
    implementation("com.caverock:androidsvg-aar:1.4")
}
