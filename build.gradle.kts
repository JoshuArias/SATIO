plugins {
    id("com.android.application") version "9.0.0" apply false
    id("com.android.library") version "9.0.0" apply false
    alias(libs.plugins.kotlin.compose) apply false

    // Google Services (Firebase)
    id("com.google.gms.google-services") version "4.4.4" apply false
}