import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.Copy
import org.gradle.jvm.toolchain.JavaLanguageVersion

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val uploadStorePath = providers.environmentVariable("PLAY_UPLOAD_STORE_FILE").orNull
val uploadStorePassword = providers.environmentVariable("PLAY_UPLOAD_STORE_PASSWORD").orNull
val uploadKeyAlias = providers.environmentVariable("PLAY_UPLOAD_KEY_ALIAS").orNull
val uploadKeyPassword = providers.environmentVariable("PLAY_UPLOAD_KEY_PASSWORD").orNull
val hasPlayUploadSigning = listOf(uploadStorePath, uploadStorePassword, uploadKeyAlias, uploadKeyPassword)
    .all { !it.isNullOrBlank() }

android {
    namespace = "org.publicphoneverifier.android"
    compileSdk = 36
    defaultConfig {
        applicationId = "org.publicphoneverifier.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "0.3.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        if (hasPlayUploadSigning) {
            create("playUpload") {
                storeFile = file(requireNotNull(uploadStorePath))
                storePassword = requireNotNull(uploadStorePassword)
                keyAlias = requireNotNull(uploadKeyAlias)
                keyPassword = requireNotNull(uploadKeyPassword)
            }
        }
    }
    buildTypes.getByName("release") {
        isMinifyEnabled = false
        if (hasPlayUploadSigning) signingConfig = signingConfigs.getByName("playUpload")
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":bitcoin-pow"))
    implementation(project(":ethereum-sync-committee"))
    implementation(project(":solana-alpenglow"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.google.android.play:app-update:2.1.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.85")
    implementation("com.google.code.gson:gson:2.11.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
}

kotlin { jvmToolchain(17) }

// Android 16's Robolectric runtime requires Java 21 even though app bytecode
// remains on Java 17. Keep the runtime choice scoped to JVM test workers.
tasks.withType<Test>().configureEach {
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(21))
    })
}

// `test-vectors/` at repository root is the sole fixture source. Generate
// the app's `assets/fixtures/` tree at build time because the live app imports
// these same vectors into its private test-lab storage.
val authoritativeVectors = rootProject.projectDir.parentFile.resolve("test-vectors")
val generatedFixtureAssets = layout.buildDirectory.dir("generated/fixture-assets").get().asFile
val copyAuthoritativeFixtures by tasks.registering(Copy::class) {
    from(authoritativeVectors)
    into(generatedFixtureAssets.resolve("fixtures"))
}
android.sourceSets.getByName("main").assets.srcDir(generatedFixtureAssets)
tasks.named("preBuild").configure {
    dependsOn(copyAuthoritativeFixtures)
}

