import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
}

kotlin {
    android {
        namespace = "life.harness.data"
        compileSdk = libs.versions.android.compileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }
    jvm { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }
    sourceSets {
        // Both consumers have java.io and javax.crypto. Keep these off native targets.
        getByName("jvmMain").kotlin.srcDir("src/jvmCommonMain/kotlin")
        getByName("androidMain").kotlin.srcDir("src/jvmCommonMain/kotlin")
        getByName("jvmTest").dependencies { implementation(kotlin("test-junit")) }
    }
}
