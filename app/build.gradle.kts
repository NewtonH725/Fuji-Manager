plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

fun readLocalEnvMap(): Map<String, String> {
    val envFile = rootProject.file(".env")
    if (!envFile.isFile) return emptyMap()
    val map = mutableMapOf<String, String>()
    envFile.readLines(Charsets.UTF_8).forEach { rawLine ->
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#") || !line.contains("=")) return@forEach
        val idx = line.indexOf('=')
        val key = line.substring(0, idx).trim()
        val value = line.substring(idx + 1).trim().trim('"', '\'')
        if (key.isNotEmpty() && value.isNotEmpty()) {
            map[key] = value
        }
    }
    return map
}

val localEnv = readLocalEnvMap()
fun resolveSigningVar(name: String): String? =
    System.getenv(name)?.takeIf { it.isNotBlank() } ?: localEnv[name]?.takeIf { it.isNotBlank() }

android {
    namespace = "com.fujimanager"
    compileSdk = 35
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.fujimanager"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "GITHUB_REPO_OWNER", "\"NewtonH725\"")
        buildConfigField("String", "GITHUB_REPO_NAME", "\"Fuji-Manager\"")

        ndk {
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                arguments("-DANDROID_STL=none")
                cFlags("-std=c11", "-Wall")
            }
        }
    }

    val keystorePath = resolveSigningVar("SIGNING_KEYSTORE_PATH")
    val storePasswordValue = resolveSigningVar("SIGNING_STORE_PASSWORD")
    val keyAliasValue = resolveSigningVar("SIGNING_KEY_ALIAS")
    val keyPasswordValue = resolveSigningVar("SIGNING_KEY_PASSWORD")
    val resolvedKeystoreFile = keystorePath?.let { path ->
        val candidate = file(path)
        if (candidate.isFile) candidate else rootProject.file(path)
    }?.takeIf { it.isFile }

    signingConfigs {
        if (resolvedKeystoreFile != null &&
            storePasswordValue != null &&
            keyAliasValue != null &&
            keyPasswordValue != null
        ) {
            create("release") {
                storeFile = resolvedKeystoreFile
                storePassword = storePasswordValue
                keyAlias = keyAliasValue
                keyPassword = keyPasswordValue
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
