import java.util.Properties

plugins { id("com.android.application") }

// Chave que assina o app. Sem ela não dá para atualizar por cima do que já está instalado.
val assinatura = Properties().apply {
    val f = File(System.getProperty("user.home"), ".android/storagecam-assinatura.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "io.github.wisleymoura.storagecam"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.github.wisleymoura.storagecam"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "1.1.1"
    }
    buildFeatures { buildConfig = true }
    signingConfigs {
        if (assinatura.isNotEmpty()) create("final") {
            storeFile = file(assinatura.getProperty("arquivo"))
            storePassword = assinatura.getProperty("senha")
            keyAlias = "storagecam"
            keyPassword = assinatura.getProperty("senha")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("final")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// A única biblioteca de fora: a janela de login do Google, que dispensa guardar segredo no app.
dependencies { implementation("com.google.android.gms:play-services-auth:22.0.0") }
