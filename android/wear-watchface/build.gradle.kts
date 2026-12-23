import java.util.Properties

plugins {
    id("com.android.application")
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

android {
    namespace = "com.brickemupy.watchface"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.brickemupy.watchface"
        minSdk = 33
        targetSdk = 34
        versionCode = 16
        versionName = "2.1.0"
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
            val relSigning = signingConfigs.getByName("release")
            signingConfig = if (relSigning.storeFile != null) relSigning else signingConfigs.getByName("debug")
        }
    }
}
