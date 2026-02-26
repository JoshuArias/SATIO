plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    id("com.google.gms.google-services")
}

android {

    buildFeatures {
        buildConfig = true
    }

    namespace = "com.satio.satio"
    compileSdk = 36

    defaultConfig {
        buildConfigField(
            "String",
            "REWARDED_AD_UNIT_ID",
            "\"ca-app-pub-3940256099942544/5224354917\""
        )
        applicationId = "com.satio.satio"
        minSdk = 24
        targetSdk = 36
        versionCode = 2
        versionName = "1.0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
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
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    testImplementation(libs.junit.junit)
    testImplementation(libs.junit.junit)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // Unit / instrumentation tests
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.1")

    implementation("com.google.android.gms:play-services-ads:24.9.0")
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Firebase BoM (maneja versiones)
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))

    // Firestore
    implementation("com.google.firebase:firebase-firestore-ktx")

    // (Recomendado) Analytics para que Firebase “amarre” bien
    implementation("com.google.firebase:firebase-analytics-ktx")
    testImplementation(kotlin("test"))
}