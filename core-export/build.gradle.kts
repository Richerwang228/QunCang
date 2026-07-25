plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.wangzexiang.quncang.export"
    compileSdk = 35

    defaultConfig { minSdk = 29 }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(project(":core-telegram-api"))
    api(libs.commons.compress)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.gson)
    testImplementation(libs.junit4)
}

// Scale tests intentionally run under a phone-like heap ceiling. They cover 100k HTML/manifest
// records, 65k-entry Zip64 verification and the streamed 4 GiB+1 data-descriptor case.
tasks.withType<Test>().configureEach {
    maxHeapSize = "192m"
}
