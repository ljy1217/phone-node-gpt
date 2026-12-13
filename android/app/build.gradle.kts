import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.Copy
import org.gradle.jvm.toolchain.JavaLanguageVersion

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val pondReleaseStorePath = providers.environmentVariable("POND_RELEASE_STORE_FILE").orNull
val pondReleaseStorePassword = providers.environmentVariable("POND_RELEASE_STORE_PASSWORD").orNull
val pondReleaseKeyAlias = providers.environmentVariable("POND_RELEASE_KEY_ALIAS").orNull
val pondReleaseKeyPassword = providers.environmentVariable("POND_RELEASE_KEY_PASSWORD").orNull
val hasPondReleaseSigning = listOf(pondReleaseStorePath, pondReleaseStorePassword, pondReleaseKeyAlias, pondReleaseKeyPassword)
    .all { !it.isNullOrBlank() }

android {
    namespace = "org.publicphoneverifier.android"
    compileSdk = 36
    defaultConfig {
        applicationId = "org.publicphoneverifier.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 3
        versionName = "0.3.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        if (hasPondReleaseSigning) {
            create("pondRelease") {
                storeFile = file(requireNotNull(pondReleaseStorePath))
                storePassword = requireNotNull(pondReleaseStorePassword)
                keyAlias = requireNotNull(pondReleaseKeyAlias)
                keyPassword = requireNotNull(pondReleaseKeyPassword)
            }
        }
    }
    buildTypes.getByName("release") {
        isMinifyEnabled = false
        if (hasPondReleaseSigning) signingConfig = signingConfigs.getByName("pondRelease")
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
    testImplementation("org.robolectric:robolectric:4.16")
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

