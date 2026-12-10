import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm")
    application
}

dependencies {
    implementation(project(":api"))
    testImplementation(kotlin("test"))
}

val baselineRoot = providers.gradleProperty("mobile1BaselineRoot")
    .orElse(providers.environmentVariable("MOBILE1_BASELINE_ROOT"))
    .orElse("${rootProject.projectDir.parentFile.parentFile}/기준판/모바일1")
    .get()
val bitcoinHeaderSource = file("$baselineRoot/adapters/bitcoin-pow/src/main/kotlin/bitcoin/BitcoinHeader.kt")
require(bitcoinHeaderSource.isFile) { "Set -Pmobile1BaselineRoot or MOBILE1_BASELINE_ROOT to the preserved baseline root: $baselineRoot" }
tasks.withType<KotlinCompile>().configureEach {
    source(bitcoinHeaderSource)
}

// Use the active JDK; Kotlin/JVM defaults to bytecode compatible with the Android/JVM baseline.

application { mainClass.set("mobile1.lab.worker1.Worker1ProofCliKt") }

tasks.test {
    systemProperty("mobile1.fixtureRoot", baselineRoot)
}
