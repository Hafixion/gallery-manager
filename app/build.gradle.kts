plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
val build = (System.getenv("GM_BUILD") ?: "1").toInt()
android {
    namespace = "app.gallerymanager"
    compileSdk = 35
    defaultConfig {
        applicationId = "app.gallerymanager"
        minSdk = 31
        targetSdk = 35
        versionCode = build
        versionName = "0.1.$build"
    }
    signingConfigs {
        create("gm") {
            val p = System.getenv("GM_KEYSTORE")
            if (p != null) {
                storeFile = file(p); storeType = "pkcs12"
                storePassword = System.getenv("GM_KEY_PASSWORD"); keyAlias = "gm"
                keyPassword = System.getenv("GM_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release { signingConfig = signingConfigs.getByName("gm"); isMinifyEnabled = false }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
}
dependencies {
    val bom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(bom)
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.media3:media3-transformer:1.5.1")
    implementation("androidx.media3:media3-effect:1.5.1")
    implementation("androidx.media3:media3-common:1.5.1")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
}
