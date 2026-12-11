import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.Copy

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseStorePath = providers.environmentVariable("MOBILE1_RELEASE_STORE_FILE").orNull
val releaseStorePassword = providers.environmentVariable("MOBILE1_RELEASE_STORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("MOBILE1_RELEASE_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("MOBILE1_RELEASE_KEY_PASSWORD").orNull
val hasReleaseSigning = listOf(releaseStorePath, releaseStorePassword, releaseKeyAlias, releaseKeyPassword)
    .all { !it.isNullOrBlank() }

android {
    namespace = "org.publicphoneverifier.android"
    compileSdk = 35
    defaultConfig {
        applicationId = "org.publicphoneverifier.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        if (hasReleaseSigning) {
            create("mobile1Release") {
                storeFile = file(requireNotNull(releaseStorePath))
                storePassword = requireNotNull(releaseStorePassword)
                keyAlias = requireNotNull(releaseKeyAlias)
                keyPassword = requireNotNull(releaseKeyPassword)
            }
        }
    }
    buildTypes.getByName("release") {
        isMinifyEnabled = false
        if (hasReleaseSigning) signingConfig = signingConfigs.getByName("mobile1Release")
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
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.85")
    implementation("com.google.code.gson:gson:2.11.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}

kotlin { jvmToolchain(17) }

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

