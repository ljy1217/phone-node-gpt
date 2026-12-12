plugins {
    kotlin("jvm")
    application
}

repositories { mavenCentral() }

dependencies {
    implementation(project(":api"))
    implementation(project(":worker1-proof"))
    implementation("com.google.code.gson:gson:2.11.0")
    testImplementation(kotlin("test-junit"))
}

kotlin { jvmToolchain(17) }

application { mainClass.set("mobile1.worker4.Worker4SchedulerCliKt") }

val baselineRoot = providers.gradleProperty("mobile1BaselineRoot")
    .orElse(providers.environmentVariable("MOBILE1_BASELINE_ROOT"))
    .orElse(rootProject.projectDir.parentFile.parentFile.resolve("기준판/모바일1").absolutePath)
    .get()

tasks.test {
    useJUnit()
    systemProperty("mobile1.fixtureRoot", baselineRoot)
}
