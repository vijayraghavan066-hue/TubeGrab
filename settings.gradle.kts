pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "TubeGrab"
include(":app")       // TubeGrab
include(":spellbee")  // Spell Bee Champ
include(":gate")      // Gate Remote
include(":tidy")      // Phone Tidy
include(":proshot")   // ProShot camera
