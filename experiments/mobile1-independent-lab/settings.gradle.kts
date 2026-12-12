pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "mobile1-independent-lab"
include(":api", ":worker1-proof", ":worker2-ethereum", ":worker3-transport", ":worker4-scheduler", ":supervisor-combined", ":app")
project(":worker4-scheduler").projectDir = file("../worker4-scheduler")
