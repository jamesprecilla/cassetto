import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// L'indirizzo proposto al primo accesso: "cassetto.address=http://..." in android/local.properties.
val address = Properties().apply { rootProject.file("local.properties").takeIf { it.exists() }?.reader()?.use(::load) }.getProperty("cassetto.address", "")

android {
    namespace = "it.cassetto.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "it.cassetto.app"
        minSdk = 29
        targetSdk = 36
        versionCode = 4
        versionName = "1.3"
        buildConfigField("String", "ADDRESS", "\"$address\"")
    }
    buildFeatures { compose = true; buildConfig = true }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // La chiave di debug del Mac: va bene per il proprio telefono, non per il Play Store.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    implementation("androidx.media3:media3-ui:1.11.2")
    implementation("org.commonmark:commonmark:0.33.0")
    implementation("org.commonmark:commonmark-ext-gfm-tables:0.33.0")
    implementation("org.commonmark:commonmark-ext-task-list-items:0.33.0")
    testImplementation("junit:junit:4.13.2")
}
