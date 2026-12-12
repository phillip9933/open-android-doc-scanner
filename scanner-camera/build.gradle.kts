plugins { id("com.android.library") }
android { namespace="dev.offlinescan.camera"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    ndkVersion = "28.2.13676358"
    defaultConfig { minSdk=26; testInstrumentationRunner="androidx.test.runner.AndroidJUnitRunner" }
    compileOptions { sourceCompatibility=JavaVersion.VERSION_17; targetCompatibility=JavaVersion.VERSION_17 }
}
dependencies { api(project(":scanner-core")); implementation(project(":scanner-processing-opencv"))
    // Still capture uses PreviewView. Video recording brings Media3 network monitoring.
    api(libs.camera.view) { exclude(group = "androidx.camera", module = "camera-video") }
    implementation(libs.camera.camera2); implementation(libs.camera.lifecycle)
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7"); testImplementation("junit:junit:4.13.2") }


