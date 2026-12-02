plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.k2fsa.sherpa.onnx"
    compileSdk = 36

    defaultConfig {
        minSdk = 21
    }
}

dependencies {
    api(files("libs/sherpa-onnx-2.0.3.jar"))
    implementation("org.jetbrains.kotlin:kotlin-stdlib:${libs.versions.kotlin.get()}")
}
