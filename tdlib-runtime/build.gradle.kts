plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "org.drinkless.tdlib.runtime"
    compileSdk = 35

    defaultConfig {
        minSdk = 29
        ndk {
            abiFilters += setOf("arm64-v8a", "x86_64")
        }
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets.named("main") {
        java.srcDir("generated/java")
        jniLibs.srcDir("generated/jniLibs")
        resources.srcDir("src/main/resources")
    }
}

dependencies {
    compileOnly("androidx.annotation:annotation:1.10.0")
}
