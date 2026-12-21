import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// La firma vive fuera del repositorio (firma/ está en .gitignore)
val signing = Properties().apply {
    val f = rootProject.file("firma/firma.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.triguisoft.iptvplayer"
    compileSdk = 33

    defaultConfig {
        applicationId = "com.triguisoft.iptvplayer"
        minSdk = 24
        targetSdk = 33
        versionCode = 201
        versionName = "2.0.1"
        // Repositorio donde la app busca versiones nuevas
        buildConfigField("String", "UPDATE_REPO", "\"${project.findProperty("updateRepo")}\"")
        buildConfigField("String", "UPDATE_API", "\"${project.findProperty("updateApi")}\"")
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
            if (project.hasProperty("emulador")) abiFilters += "x86_64"
        }
    }

    signingConfigs {
        if (signing.containsKey("storeFile")) create("propia") {
            storeFile = rootProject.file("firma/" + signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("propia")
        }
    }
    buildFeatures { viewBinding = true }
    lint { checkReleaseBuilds = false }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions { jvmTarget = "1.8" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.10.1")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.9.0")
    implementation("androidx.recyclerview:recyclerview:1.3.1")
    // Motor de VLC: decodifica AC3/E-AC3 por software, sin depender de la tablet
    implementation("org.videolan.android:libvlc-all:3.6.0")
}
