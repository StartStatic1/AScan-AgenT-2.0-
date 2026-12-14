plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ascan.ascanagent"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ascan.ascanagent"
        minSdk = 24
        targetSdk = 34
        versionCode = 303
        versionName = "2.1.3-native"

        // Servidor de licencas embutido (placeholder configuravel no build).
        // CI: definir ASCAN_SERVER_BASE / ASCAN_SIGNING_SHA256 nos Secrets
        // quando o servidor e o hash oficial estiverem prontos.
        val serverBase = System.getenv("ASCAN_SERVER_BASE")?.ifBlank { null }
            ?: "https://ascan.streamflixvip.online"
        buildConfigField("String", "ASCAN_SERVER_BASE", "\"$serverBase\"")
        val signingSha = System.getenv("ASCAN_SIGNING_SHA256")?.ifBlank { null } ?: ""
        buildConfigField("String", "ASCAN_SIGNING_SHA256", "\"$signingSha\"")
    }

    signingConfigs {
        create("fixed") {
            // Mesma chave de sempre (a assinatura NAO pode mudar: o Android
            // recusa atualizar o app instalado com outra assinatura).
            // O keystore vem dos GitHub Secrets (KEYSTORE_B64); em dev local
            // cai para o arquivo do repo, se existir.
            val ks = file(System.getenv("KEYSTORE_PATH") ?: "../keystore/ascan-native.keystore")
            if (ks.exists()) {
                storeFile = ks
                // Senhas via variaveis de ambiente (Secrets no CI); o
                // fallback "android" mantem o build local funcionando.
                storePassword = System.getenv("KEYSTORE_PASSWORD")?.ifBlank { "android" } ?: "android"
                keyAlias = "ascan"
                keyPassword = System.getenv("KEY_PASSWORD")?.ifBlank { "android" } ?: "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val fixed = signingConfigs.findByName("fixed")
            if (fixed != null && fixed.storeFile != null && fixed.storeFile!!.exists()) {
                signingConfig = fixed
            }
        }
        debug {
            isMinifyEnabled = false
            val fixed = signingConfigs.findByName("fixed")
            if (fixed != null && fixed.storeFile != null && fixed.storeFile!!.exists()) {
                signingConfig = fixed
            }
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
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.foundation:foundation")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.json:json:20240303")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
