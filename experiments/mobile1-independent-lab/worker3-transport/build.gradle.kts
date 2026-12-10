plugins {
    kotlin("jvm")
    application
}

repositories { mavenCentral() }

dependencies {
    implementation(project(":api"))
    implementation("com.google.code.gson:gson:2.11.0")
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.3")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
}
tasks.withType<JavaCompile>().configureEach {
    sourceCompatibility = "1.8"
    targetCompatibility = "1.8"
}

application { mainClass.set("mobile1.worker3.TransportExperimentCliKt") }

val baselineRoot = providers.gradleProperty("mobile1BaselineRoot")
    .orElse(providers.environmentVariable("MOBILE1_BASELINE_ROOT"))
    .orElse(rootProject.projectDir.parentFile.parentFile.resolve("기준판/모바일1").absolutePath)
    .get()

tasks.test {
    useJUnitPlatform()
    systemProperty("mobile1.fixtureRoot", baselineRoot)
}
