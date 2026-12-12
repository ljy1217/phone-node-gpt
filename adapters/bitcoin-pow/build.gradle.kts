import java.time.Duration
plugins {
    kotlin("jvm")
    application
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":core"))
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
}

tasks.test { useJUnitPlatform() }

tasks.test {
    testLogging { events("started", "passed", "failed") }
    timeout.set(Duration.ofMinutes(4))
}
application { mainClass.set("bitcoin.LiveCheckKt") }
