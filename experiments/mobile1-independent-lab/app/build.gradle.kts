import org.gradle.api.tasks.Copy

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "mobile1.lab.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "mobile1.lab.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1-experiment"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Every experiment module contributes its own META-INF/services entry for
    // MobileExperiment. Keep all providers in the APK so ServiceLoader can
    // discover the same five suites that the JVM tests see.
    packaging {
        resources {
            merges += "META-INF/services/**"
        }
    }
}

// Keep root test-vectors/ as the only committed fixture source. Generate the
// assets/fixtures tree because the app's offline experiment runner imports it.
val authoritativeVectors = rootProject.projectDir.parentFile.parentFile.resolve("test-vectors")
val generatedFixtureAssets = layout.buildDirectory.dir("generated/fixture-assets").get().asFile
val copyAuthoritativeFixtures by tasks.registering(Copy::class) {
    from(authoritativeVectors)
    into(generatedFixtureAssets.resolve("fixtures"))
}
android.sourceSets.getByName("main").assets.srcDir(generatedFixtureAssets)
tasks.named("preBuild").configure {
    dependsOn(copyAuthoritativeFixtures)
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":api"))
    implementation(project(":worker1-proof"))
    implementation(project(":worker2-ethereum"))
    implementation(project(":worker3-transport"))
    implementation(project(":worker4-scheduler"))
    implementation(project(":supervisor-combined"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
