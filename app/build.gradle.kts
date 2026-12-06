plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.miloandroid"
    compileSdk = 36

    defaultConfig {
        // Définitif dès le premier envoi au Play Store. Le paquet Kotlin
        // (`namespace`) reste com.miloandroid : seul cet identifiant est public.
        applicationId = "com.leodurand.milo"
        // PixelCopy depuis une fenêtre (mesure sous la barre d'état) : Android 8.
        minSdk = 26
        targetSdk = 36
        versionCode = 3
        versionName = "1.2"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // La clé d'envoi du Play Store, hors du dépôt : ~/.gradle/gradle.properties
    // porte son chemin et ses mots de passe (MILO_UPLOAD_*). Sans eux, la
    // release se construit non signée, et le Play Store la refuse.
    val uploadStoreFile = providers.gradleProperty("MILO_UPLOAD_STORE_FILE").orNull
    signingConfigs {
        if (uploadStoreFile != null) {
            create("upload") {
                storeFile = file(uploadStoreFile)
                storePassword = providers.gradleProperty("MILO_UPLOAD_STORE_PASSWORD").get()
                keyAlias = providers.gradleProperty("MILO_UPLOAD_KEY_ALIAS").get()
                keyPassword = providers.gradleProperty("MILO_UPLOAD_KEY_PASSWORD").get()
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("upload")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.media)
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
