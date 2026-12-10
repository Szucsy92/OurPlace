// ══════════════════════════════════════════════════════════════════════
// settings.gradle.kts — a Gradle-projekt beállításai
// Tárolók (Google, Maven Central) és az egyetlen modul: :app.
// ══════════════════════════════════════════════════════════════════════

pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
rootProject.name = "OurPlace"
include(":app")
