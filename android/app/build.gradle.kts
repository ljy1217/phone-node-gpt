import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.Copy

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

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
    testOptions { unitTests.isIncludeAndroidResources = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":solana-compatible"))
    implementation(project(":bitcoin-pow"))
    implementation(project(":ethereum-sync-committee"))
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

// Keep Android JVM tests pointed at the repository's one authoritative
// test-vectors/ directory.
tasks.withType<Test>().configureEach {
    workingDir = rootProject.projectDir.parentFile
}
