plugins { kotlin("jvm") }
kotlin { jvmToolchain(17) }
dependencies {
    testImplementation(project(":core"))
    testImplementation(kotlin("test")); testRuntimeOnly("org.junit.platform:junit-platform-launcher"); testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
}
tasks.test { useJUnitPlatform(); testLogging { events("passed", "failed", "skipped"); showStandardStreams = true } }
