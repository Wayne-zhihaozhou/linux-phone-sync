plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.linearphonesync"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.linearphonesync"
        minSdk = 24
        targetSdk = 34
        versionCode = 7
        versionName = "0.4.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
}

// 编译 debug 后，把产物复制为带版本号的文件名到 dist/（如 linux-phone-sync-0.3.3-debug.apk）。
// 用法：./gradlew copyVersionedDebugApk （会先触发 assembleDebug）。
tasks.register("copyVersionedDebugApk") {
    group = "build"
    description = "复制 debug APK 为带版本号的文件名到 dist/"
    dependsOn("assembleDebug")
    doLast {
        val proj = project
        val androidExt = proj.extensions.getByName("android") as com.android.build.gradle.AppExtension
        val versionName = androidExt.defaultConfig.versionName ?: "0.0.0"
        val src = proj.file("build/outputs/apk/debug/app-debug.apk")
        if (!src.exists()) return@doLast
        val dstDir = proj.file("../../dist").apply { mkdirs() }
        src.copyTo(proj.file("${dstDir.path}/linux-phone-sync-${versionName}-debug.apk"), overwrite = true)
    }
}
