import com.android.build.api.variant.FilterConfiguration
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    id("org.jetbrains.kotlin.kapt")
}

val localProperties = Properties().apply {
    val localFile = rootProject.file("local.properties")
    if (localFile.isFile) localFile.reader(Charsets.UTF_8).use { load(it) }
}
val signingKeys = listOf("NATIVE_KEYSTORE_PATH", "NATIVE_STORE_PASSWORD", "NATIVE_KEY_ALIAS", "NATIVE_KEY_PASSWORD")
val signingEnvironment = signingKeys.associateWith { providers.environmentVariable(it).orNull }
val useEnvironmentSigning = signingEnvironment.values.any { it != null }
val releaseSigning = if (useEnvironmentSigning) {
    signingEnvironment
} else {
    signingKeys.associateWith(localProperties::getProperty)
}
val hasReleaseSigning = releaseSigning.values.any { it != null }
if (hasReleaseSigning) {
    val missing = signingKeys.filter { releaseSigning[it].isNullOrBlank() }
    val source = if (useEnvironmentSigning) "environment" else "local.properties"
    check(missing.isEmpty()) { "Missing release signing properties in $source: ${missing.joinToString()}" }
}

val speechDependencies = layout.buildDirectory.dir("speech-dependencies")
val releaseApkSuffixes = mapOf("arm64-v8a" to "armv8", "armeabi-v7a" to "armv7")
val modelAssets = speechDependencies.map { it.dir("zipformer-assets") }
val testAssets = speechDependencies.map { it.dir("test-assets") }
val modelBase = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01/resolve/763e4e5169ede1a08c65ee03b20ee6adb797ad0a"

fun fetchVerified(url: String, local: File, expected: String) {
    fun digest(file: File): String {
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var count = input.read(buffer)
            while (count != -1) {
                sha.update(buffer, 0, count)
                count = input.read(buffer)
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    if (local.isFile && digest(local) == expected) return
    local.parentFile.mkdirs()
    val pending = File(local.parentFile, "${local.name}.partial")
    try {
        val connection = URI(url).toURL().openConnection().apply {
            connectTimeout = 30_000
            readTimeout = 90_000
        }
        connection.getInputStream().use { input -> pending.outputStream().use { input.copyTo(it) } }
        check(digest(pending) == expected) { "SHA-256 mismatch for ${local.name}" }
        Files.move(pending.toPath(), local.toPath(), StandardCopyOption.REPLACE_EXISTING)
    } finally {
        pending.delete()
    }
}

val prepareSpeech = tasks.register("prepareSpeech") {
    val artifacts = listOf(
        Triple(modelAssets.get().file("asr/model.int8.onnx").asFile, "$modelBase/model.int8.onnx", "68c9c943840f7d9cf3e8a4970ba50f404feb5277f611fa82b7e72267786fa84a"),
        Triple(modelAssets.get().file("asr/tokens.txt").asFile, "$modelBase/tokens.txt", "6fed8c6c248516f38e7faa19404b57413e8ce259f1cbc1fa4aebc86eac32fdfd"),
        Triple(modelAssets.get().file("asr/bbpe.model").asFile, "$modelBase/bbpe.model", "503204e0690eff065e30d0e01898c9ab06d0e6dc376a741eb6846198f95b2f82"),
    )
    inputs.property("sources", artifacts.map { listOf(it.second, it.third) })
    outputs.files(artifacts.map { it.first })
    doLast { artifacts.forEach { (file, url, sha) -> fetchVerified(url, file, sha) } }
}

val prepareSpeechTest = tasks.register("prepareSpeechTest") {
    val sample = testAssets.get().file("mandarin.wav").asFile
    val url = "$modelBase/test_wavs/0.wav"
    val sha = "668bf8df51a10027b84d5d8816a1ce11ae93545538dc05cfe2aa6811d399c250"
    inputs.property("source", listOf(url, sha))
    outputs.file(sample)
    doLast { fetchVerified(url, sample, sha) }
}

android {
    namespace = "com.photophonograph.app"
    compileSdk = 36
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        applicationId = "com.photophonograph.app"
        minSdk = 28
        targetSdk = 36
        versionCode = 13
        versionName = "1.2.5"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    // AGP 8.13 exposes APK naming through ApkVariantOutput.
    @Suppress("DEPRECATION")
    applicationVariants.all {
        val buildTypeName = buildType.name
        val apkVersion = versionName
        outputs.withType<com.android.build.gradle.api.ApkVariantOutput>().configureEach {
            val abi = getFilter(com.android.build.VariantOutput.FilterType.ABI)
            if (buildTypeName == "release") {
                val suffix = if (abi == null) "all" else releaseApkSuffixes[abi]
                if (suffix != null) outputFileName = "photo-phonograph-v$apkVersion-$suffix.apk"
            } else if (buildTypeName == "debug" && abi == null) {
                outputFileName = "app-debug.apk"
            }
        }
    }

    sourceSets.getByName("main").assets.srcDir(files(modelAssets).builtBy(prepareSpeech))
    sourceSets.getByName("androidTest").assets.srcDir(files(testAssets).builtBy(prepareSpeechTest))

    if (hasReleaseSigning) {
        val keystore = rootProject.file(checkNotNull(releaseSigning["NATIVE_KEYSTORE_PATH"]))
        check(keystore.isFile) { "Configured release keystore was not found" }
        val releaseConfig = signingConfigs.create("release") {
            storeFile = keystore
            storePassword = releaseSigning["NATIVE_STORE_PASSWORD"]
            keyAlias = releaseSigning["NATIVE_KEY_ALIAS"]
            keyPassword = releaseSigning["NATIVE_KEY_PASSWORD"]
        }
        buildTypes.named("release") { signingConfig = releaseConfig }
    }

    packaging { jniLibs.useLegacyPackaging = false }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val abi = output.filters.firstOrNull { it.filterType == FilterConfiguration.FilterType.ABI }?.identifier
            if (abi != null && (variant.buildType != "release" || abi !in releaseApkSuffixes)) {
                output.enabled.set(false)
            }
        }
    }
}

kotlin { jvmToolchain(17) }

kapt { arguments { arg("room.schemaLocation", file("schemas").absolutePath) } }

tasks.named("preBuild") { dependsOn(prepareSpeech) }
tasks.matching {
    it.name.endsWith("AndroidTestAssets") ||
        ("AndroidTest" in it.name && ("LintModel" in it.name || it.name.startsWith("lint")))
}.configureEach { dependsOn(prepareSpeechTest) }

dependencies {
    implementation(project(":sherpa-onnx"))
    implementation(project(":rbt3"))
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.navigation.fragment)
    implementation(libs.androidx.drawerlayout)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.viewpager2)
    implementation(libs.material)
    implementation(libs.androidx.room.runtime)
    kapt(libs.androidx.room.compiler)
    implementation(libs.androidx.work.runtime)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}
