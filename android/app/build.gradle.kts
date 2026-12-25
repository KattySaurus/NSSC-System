plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.ssc.transmitter"
    compileSdk = 36

    buildFeatures { compose = true }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("NSSC_KEYSTORE_PATH")
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("NSSC_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("NSSC_KEY_ALIAS")
                keyPassword = System.getenv("NSSC_KEY_PASSWORD")
            }
        }
    }

    defaultConfig {
        applicationId = "com.ssc.transmitter"
        minSdk = 26
        targetSdk = 36
        // CI run numbers are monotonic across dev builds and tagged releases.
        val ciRun = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
        val tagVersion = System.getenv("GITHUB_REF_NAME")
            ?.takeIf { System.getenv("GITHUB_REF_TYPE") == "tag" && Regex("""v\d+\.\d+\.\d+""").matches(it) }
            ?.removePrefix("v")
        versionCode = if (ciRun != null) 100000 + ciRun else 1500
        versionName = when {
            tagVersion != null -> tagVersion
            ciRun != null -> "1.5.0-dev.$ciRun"
            else -> "1.5.0"
        }
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation(platform("androidx.compose:compose-bom:2025.01.00"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
