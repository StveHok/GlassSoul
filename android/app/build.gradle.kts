import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    packaging.resources.excludes += setOf("win32-*/iroh_ffi.dll", "darwin-*/libiroh_ffi.dylib", "linux-*/libiroh_ffi.so")
    namespace = "wtf.mahdi.glassesconnect"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.glasssoul.app"
        minSdk = 24
        targetSdk = 37
        // Override these when preparing a versioned build.
        versionCode = providers.environmentVariable("VERSION_CODE").orNull?.toInt() ?: 10101
        versionName = providers.environmentVariable("VERSION_NAME").orNull ?: "1.1.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Release signing: env (CI secrets) first, then local.properties (release.storeFile,
    // release.storePassword, release.keyAlias, release.keyPassword). storeFile is relative to
    // the project root. Without a keystore the release APK is unsigned.
    val signing = { envName: String, prop: String ->
        providers.environmentVariable(envName).orNull ?: localProps.getProperty(prop)
    }
    signingConfigs {
        signing("DEBUG_KEYSTORE", "debug.storeFile")?.let { path ->
            val storePass = signing("DEBUG_KEYSTORE_PASSWORD", "debug.storePassword")
            getByName("debug") {
                storeFile = rootProject.file(path)
                storePassword = storePass
                keyAlias = signing("DEBUG_KEY_ALIAS", "debug.keyAlias") ?: "xiaolink"
                keyPassword = signing("DEBUG_KEY_PASSWORD", "debug.keyPassword") ?: storePass
            }
        }
        signing("RELEASE_KEYSTORE", "release.storeFile")?.let { path ->
            val storePass = signing("RELEASE_KEYSTORE_PASSWORD", "release.storePassword")
            create("release") {
                storeFile = rootProject.file(path)
                storePassword = storePass
                keyAlias = signing("RELEASE_KEY_ALIAS", "release.keyAlias") ?: "xiaolink"
                // PKCS12: key password is the store password unless set.
                keyPassword = signing("RELEASE_KEY_PASSWORD", "release.keyPassword") ?: storePass
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation("computer.iroh:iroh-android:1.2.0")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.coil.compose)
    implementation(libs.coil.video)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.9.0")
    implementation(libs.media3.transformer)
    implementation(libs.media3.effect)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
