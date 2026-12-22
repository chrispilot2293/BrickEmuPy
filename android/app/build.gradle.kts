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
val generatedPyDir = layout.buildDirectory.dir("brickemupy_py")
val generatedAssetsDir = layout.buildDirectory.dir("brickemupy_assets")

val syncBrickEmuPython by tasks.registering(Sync::class) {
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
}

val syncBrickEmuAssets by tasks.registering(Sync::class) {
    into(generatedAssetsDir.map { it.dir("bricks") })
    from(File(repoRoot, "assets")) {
        exclude("**/__pycache__/**", "**/.DS_Store")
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

fun resolveBuildPython(): List<String> {
    val override = providers.gradleProperty("chaquopyBuildPython").orNull
        ?: System.getenv("BRICKEMU_BUILD_PYTHON")
    if (!override.isNullOrBlank()) {
        return override.split(" ").filter { it.isNotBlank() }
    }
    val isWindows = System.getProperty("os.name").lowercase().contains("win")
    if (isWindows) {
        val candidates = listOf(
            File(System.getenv("LOCALAPPDATA") ?: "", "Programs/Python/Python312/python.exe"),
            File("C:/Python312/python.exe"),
            File("C:/Program Files/Python312/python.exe")
        )
        candidates.firstOrNull { it.exists() }?.let { return listOf(it.absolutePath) }
        return listOf("py", "-3.12")
    } else {
        val candidates = listOf(
            "/opt/pyenv/versions/3.12.16/bin/python3.12",
            "/usr/bin/python3.12",
            "/usr/local/bin/python3.12",
            "/opt/pyenv/shims/python3.12",
            "/opt/pyenv/shims/python3"
        )
        candidates.firstOrNull { File(it).exists() }?.let { return listOf(it) }
        return listOf("python3.12")
    }
}

android {
    namespace = "com.brickemupy.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.brickemupy.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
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
            signingConfig = if (relSigning.storeFile != null) {
                relSigning
            } else {
                signingConfigs.getByName("debug")
            }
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
        freeCompilerArgs += listOf(
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
            "-opt-in=androidx.compose.foundation.layout.ExperimentalLayoutApi"
        )
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(generatedAssetsDir)
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

chaquopy {
    defaultConfig {
        version = "3.12"
        val pyCmd = resolveBuildPython()
        buildPython(*pyCmd.toTypedArray())
    }
    sourceSets {
        getByName("main") {
            srcDir("src/main/python")
            srcDir(generatedPyDir)
        }
    }
}

tasks.named("preBuild") {
    dependsOn(syncBrickEmuPython, syncBrickEmuAssets)
}

tasks.configureEach {
    if (name.contains("Python", ignoreCase = true) || name.contains("Assets", ignoreCase = true)) {
        if (name != "syncBrickEmuPython" && name != "syncBrickEmuAssets") {
            dependsOn(syncBrickEmuPython, syncBrickEmuAssets)
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.09.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.10.1")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3:1.5.0-alpha04")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.graphics:graphics-shapes:1.1.0")

    implementation("androidx.datastore:datastore-preferences:1.1.2")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.caverock:androidsvg-aar:1.4")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
