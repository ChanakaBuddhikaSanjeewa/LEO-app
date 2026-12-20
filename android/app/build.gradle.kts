plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val repoRoot = rootProject.projectDir.parentFile
val leoAssetsDir = layout.buildDirectory.dir("generated/leo-assets").get().asFile
val copyLeoWeb by tasks.registering(Copy::class) {
    into(leoAssetsDir)
    from(File(repoRoot, "web")) { into("web"); exclude("index.html", "manifest.webmanifest") }
    from(File(repoRoot, "assets")) { into("assets"); include("*.png", "*.mp4") }
    from(File(repoRoot, "web")) { include("index.html", "manifest.webmanifest") }
    doFirst {
        if (!File(repoRoot, "web/index.html").exists() || !File(repoRoot, "assets").isDirectory) {
            throw GradleException("LEO UI files not found next to android/ (looked in $repoRoot). Upload the WHOLE leo-ai-agent folder: web/, assets/ and android/ must be siblings.")
        }
    }
}

android {
    namespace = "lk.leo.agent"
    compileSdk = 34

    defaultConfig {
        applicationId = "lk.leo.agent"
        minSdk = 24
        targetSdk = 34
        versionCode = 5
        versionName = "2.3"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // LEO's web UI (../web, ../assets) is bundled into the APK so the app works without a PC.
    sourceSets.getByName("main").assets.srcDir(leoAssetsDir)
}

tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(copyLeoWeb) }
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(copyLeoWeb)
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
