pluginManagement {
    repositories { mavenCentral(); google(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
        exclusiveContent {
            forRepository { maven("https://maven.repebble.com") }
            filter {
                includeGroup("io.github.coredevices.kable")
                includeGroup("io.github.coredevices.haversine")
                includeGroup("io.github.coredevices.speex")
            }
        }
        maven("https://jitpack.io")
    }
    versionCatalogs {
        create("libs") { from(files("../../gradle/libs.versions.toml")) }
    }
}
rootProject.name = "life-harness-preview"
val modules = mutableListOf("harness-core", "harness-ui", "harness-android",
    "harness-voice", "harness-data", "harness-runtime")
if (providers.gradleProperty("withPebble").orNull == "true") {
    modules.addAll(listOf("libpebble3", "blobannotations", "blobdbgen", "harness-ble"))
}
for (module in modules) {
    include(":$module")
    project(":$module").projectDir = file("../../$module")
}
