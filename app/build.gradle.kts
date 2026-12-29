plugins { id("com.android.application") }

android {
    namespace = "uk.family.doorbell"
    compileSdk = 36

    defaultConfig {
        applicationId = "uk.family.doorbell"
        minSdk = 26
        // 34, not higher: Android 15 rules stop a boot receiver starting some kinds of service.
        targetSdk = 34
        versionCode = 2
        versionName = "1.0"
    }
    buildTypes {
        // Release builds open faster (Android only optimises non-debuggable apps). Signed with the build
        // machine's debug key so new versions install over old ones.
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
