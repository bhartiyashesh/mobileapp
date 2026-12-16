plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.compose") version "2.5.0"
    id("org.jetbrains.compose") version "1.12.2"
    application
}

repositories {
    mavenCentral()
    google()
}

kotlin {
    jvmToolchain(17)
    sourceSets.main {
        kotlin.srcDir("../../harness-core/src/commonMain/kotlin")
        kotlin.srcDir("../../harness-ui/src/commonMain/kotlin")
    }
    sourceSets.test {
        kotlin.srcDir("../../harness-core/src/commonTest/kotlin")
    }
}
dependencies {
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material3:material3:1.10.0-alpha05")
    implementation("org.jetbrains.compose.ui:ui-backhandler:1.12.2")
    testImplementation(kotlin("test-junit"))
}
application { mainClass.set("MainKt") }
