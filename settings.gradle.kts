pluginManagement {
    repositories { mavenCentral(); gradlePluginPortal() }
    resolutionStrategy { eachPlugin { if (requested.id.id == "org.jetbrains.kotlin.jvm") useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}") } }
}
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { mavenCentral() } }
rootProject.name = "모바일1"
include("core", "adapters:solana-compatible", "adapters:bitcoin-pow", "adapters:ethereum-sync-committee", "test")
include("adapters:solana-alpenglow")
