pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
    resolutionStrategy {
        eachPlugin { if (requested.id.id == "org.jetbrains.kotlin.jvm") useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:2.0.21") }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "모바일1-Android"
include(":core", ":app", ":bitcoin-pow", ":solana-compatible", ":ethereum-sync-committee")
project(":core").projectDir = file("../core")
project(":bitcoin-pow").projectDir = file("../adapters/bitcoin-pow")
project(":solana-compatible").projectDir = file("../adapters/solana-compatible")
project(":ethereum-sync-committee").projectDir = file("../adapters/ethereum-sync-committee")
project(":app").projectDir = file("app")
