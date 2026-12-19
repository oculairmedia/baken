plugins {
    id("ca.oculair.baken.android.library")
}

android {
    namespace = "ca.oculair.baken.core.testutil"
}

dependencies {
    api(project(":core:android-data"))
    api(project(":sharedLogic"))
    implementation(libs.kotlinx.coroutines.core)
    
    // Add mockk since fakes use it (relaxed relaxed = true mockk in FakeToolApi)
    implementation(libs.mockk)
    api(libs.androidx.datastore.preferences.core)
}
