plugins { alias(libs.plugins.android.library) }

android {
    namespace = "life.harness.ble"
    compileSdk = libs.versions.android.compileSdk.get().toInt()
    defaultConfig { minSdk = libs.versions.android.minSdk.get().toInt() }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.getByName("main").kotlin.srcDir("src/commonMain/kotlin")
    sourceSets.getByName("test").kotlin.srcDir("src/commonTest/kotlin")
}

dependencies {
    implementation(project(":libpebble3"))
    implementation(project(":harness-core"))
    implementation(project(":harness-runtime"))
    implementation(project(":harness-ui"))
    implementation(libs.coroutines.android)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.coroutines.test)
}
