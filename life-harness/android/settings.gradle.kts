pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories { google(); mavenCentral() }
    versionCatalogs {
        create("libs") { from(files("../../gradle/libs.versions.toml")) }
    }
}
rootProject.name = "life-harness-preview"
for (module in listOf("harness-core", "harness-ui", "harness-android")) {
    include(":$module")
    project(":$module").projectDir = file("../../$module")
}
