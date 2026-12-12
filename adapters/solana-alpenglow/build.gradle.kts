plugins { kotlin("jvm") }

kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":core"))
    implementation("com.google.code.gson:gson:2.11.0")
    // Same Bouncy Castle BLS implementation used by the existing sync-committee adapter.
    // Pure Java bytecode; no JNI/native library is required.
    implementation("org.bouncycastle:bcprov-jdk18on:1.85")
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
}

tasks.test { useJUnitPlatform() }
