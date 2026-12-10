plugins {
    kotlin("jvm")
    application
}

val preservedBaselineRoot = providers.gradleProperty("mobile1BaselineRoot")
    .orElse(rootProject.projectDir.parentFile.parentFile.resolve("기준판/모바일1").absolutePath)
    .map { file(it) }

dependencies {
    implementation(project(":api"))
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.85")
}

kotlin { jvmToolchain(17) }

application {
    mainClass.set("ethereum.Worker2EthereumExperimentKt")
}

val baselineRoot = preservedBaselineRoot.get()
kotlin.sourceSets.named("main") {
    kotlin.srcFile(baselineRoot.resolve("core/src/main/kotlin/core/MobileRuntime.kt"))
    kotlin.srcFile(baselineRoot.resolve("core/src/main/kotlin/core/Protocol.kt"))
    kotlin.srcFile(baselineRoot.resolve("adapters/ethereum-sync-committee/src/main/kotlin/ethereum/EthereumLightClient.kt"))
    kotlin.srcFile(baselineRoot.resolve("adapters/ethereum-sync-committee/src/main/kotlin/ethereum/EthereumBeaconApi.kt"))
    kotlin.srcFile(baselineRoot.resolve("adapters/ethereum-sync-committee/src/main/kotlin/ethereum/EthereumSyncCommittee.kt"))
}

sourceSets.main {
    resources.srcDir(baselineRoot.resolve("test-vectors"))
}
