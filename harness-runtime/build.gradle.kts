plugins { alias(libs.plugins.android.library) }

android {
    namespace = "life.harness.runtime"
    compileSdk = libs.versions.android.compileSdk.get().toInt()
    defaultConfig { minSdk = libs.versions.android.minSdk.get().toInt() }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    api(project(":harness-data"))
    api(project(":harness-voice"))
    implementation(project(":harness-core"))
    implementation(libs.coroutines.android)
    implementation(libs.androidx.work)
    testImplementation(libs.kotlin.test.junit)
}
