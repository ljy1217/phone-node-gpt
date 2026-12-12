plugins {
    kotlin("jvm")
    application
}

dependencies {
    implementation(project(":api"))
    implementation(project(":worker1-proof"))
    implementation(project(":worker3-transport"))
    implementation("com.google.code.gson:gson:2.11.0")
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.3")
}

kotlin { jvmToolchain(17) }

application { mainClass.set("mobile1.lab.supervisor.CombinedExperimentCliKt") }

val baselineRoot = providers.gradleProperty("mobile1BaselineRoot")
    .orElse(providers.environmentVariable("MOBILE1_BASELINE_ROOT"))
    .orElse(rootProject.projectDir.parentFile.parentFile.resolve("기준판/모바일1").absolutePath)
    .get()

tasks.test {
    useJUnitPlatform()
    systemProperty("mobile1.fixtureRoot", baselineRoot)
}
