plugins { id("com.android.library") }
android {
    namespace = "dev.offlinescan.ocr"
    compileSdk { version = release(37) { minorApiLevel = 1 } }
    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")

        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.androidTest?.sources?.assets?.addStaticSourceDirectory(
            rootProject.file("scanner-ocr-tesseract/build/ocr-test-assets").absolutePath
        )
    }
}
dependencies {
    api(project(":scanner-core"))
    implementation("androidx.annotation:annotation:1.11.0")
    testImplementation(kotlin("test-junit"))
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
