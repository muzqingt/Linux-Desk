pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "linux-desk"
include(":app")
include(":lorie")
include(":shell-loader:stub")
