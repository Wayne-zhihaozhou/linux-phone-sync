plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.linux.phonesync"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.linux.phonesync"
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

// 自定义 APK 输出文件名：用 rootProject.name(linux-phone-sync) + variant(buildType) + versionName，
// 让 APK 名与项目名/版本一致，避免 AGP 默认的 "app-*.apk"。适配 AGP 8.x 的 kotlin DSL。
androidComponents {
    onVariants(selector().all()) { variant ->
        val flavor = variant.name.replaceFirstChar { it.lowercase() } // release / debug
        val verName =
            (variant.outputs.firstOrNull()?.versionName?.get()?.takeIf { it.isNotEmpty() }) ?: "1.0"
        for (output in variant.outputs) {
            // AGP 8.x：输出名是 Property<String>，改走内部实现 VariantOutputImpl 设置。
            (output as com.android.build.api.variant.impl.VariantOutputImpl).outputFileName.set(
                "${rootProject.name}-${flavor}-${verName}.apk"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
}
