plugins { id("com.android.library") }
android { namespace="dev.offlinescan.processing"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    ndkVersion = "28.2.13676358"
    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
        minSdk=26; testInstrumentationRunner="androidx.test.runner.AndroidJUnitRunner"; ndk { abiFilters += listOf("arm64-v8a","x86_64") } }
    compileOptions { sourceCompatibility=JavaVersion.VERSION_17; targetCompatibility=JavaVersion.VERSION_17 }
}
dependencies { api(project(":scanner-core")); implementation(files("libs/opencv-java-4.12.0.jar")); implementation("androidx.exifinterface:exifinterface:1.4.1")
    val annotations = "androidx.annotation:annotation:1.11.0"
    compileOnly(annotations)
    // ExifInterface also brings annotations at runtime. Keep both classpaths consistent.
    constraints { runtimeOnly(annotations) }
    implementation(libs.onnxruntime.android)
    androidTestImplementation("androidx.test.ext:junit:1.2.1"); androidTestImplementation("androidx.test:runner:1.6.2") }


