plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// El número de versión lo pone GitHub en cada compilación (-Pvc=NUMERO).
// La app compara este número con el de la última versión publicada para avisar de actualizaciones.
val versionNumber = (project.findProperty("vc") as String?)?.toIntOrNull() ?: 3
val hasKey = file("release.p12").exists()

android {
    namespace = "com.tuyo.traductor"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.tuyo.traductor"
        minSdk = 30
        targetSdk = 34
        versionCode = versionNumber
        versionName = "build $versionNumber"
        // Solo teléfonos de 64 bits (tu Redmi lo es). Reduce el tamaño del APK.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    // Firma fija: sin ella Android no deja actualizar encima de la versión instalada.
    signingConfigs {
        create("fija") {
            if (hasKey) {
                storeFile = file("release.p12")
                storePassword = "traductor-key-2026"
                keyAlias = "traductor"
                keyPassword = "traductor-key-2026"
                storeType = "pkcs12"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasKey) signingConfigs.getByName("fija") else signingConfigs.getByName("debug")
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
    // Reconocimiento de texto en la pantalla (modelos incluidos en la app)
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    // Detección de idioma y traducción dentro del teléfono
    implementation("com.google.mlkit:language-id:17.0.6")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.android.gms:play-services-tasks:18.2.0")
    // Reconocimiento de voz en inglés dentro del teléfono (para el doblaje)
    implementation("com.alphacephei:vosk-android:0.3.47")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
}
