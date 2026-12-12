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
include(":core", ":app", ":bitcoin-pow", ":ethereum-sync-committee", ":solana-alpenglow")
project(":core").projectDir = file("../core")
project(":bitcoin-pow").projectDir = file("../adapters/bitcoin-pow")
project(":ethereum-sync-committee").projectDir = file("../adapters/ethereum-sync-committee")
project(":solana-alpenglow").projectDir = file("../adapters/solana-alpenglow")
project(":app").projectDir = file("app")
