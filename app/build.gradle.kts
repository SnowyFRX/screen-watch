plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.screenwatch"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.screenwatch"
        minSdk = 26
        targetSdk = 37
        versionCode = 20104
        versionName = "2.1.4"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // OpenCV / ML Kit 的 AAR 自带 4 种 ABI 的原生库（x86+x86_64 合计约 118MB），
        // 真机只需要 arm64-v8a。若要在 32 位老机型上运行，把 "armeabi-v7a" 加回来即可。
        ndk {
            abiFilters += setOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            // R8 代码压缩 + 资源压缩：debug 包里的 13MB dex 与大量未用资源都会被剔除
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 个人自用：复用 debug 签名，可直接覆盖安装旧包；要上架请换成正式签名
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    // 只保留中英文资源，其余约 90 种语言（Material/AppCompat 自带）全部剔除
    androidResources {
        localeFilters.addAll(listOf("zh", "en"))
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        // 主界面底部的版本号直接读 BuildConfig，避免和 versionName 不同步
        buildConfig = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        jniLibs {
            // 原生库压缩存储：APK 体积明显更小（安装时由系统解压到 /data）
            useLegacyPackaging = true
        }
    }

    // 强制原生库按 16KB 页面对齐（Android 15+ 兼容性）
    experimentalProperties["android.nativeLibraryAlignmentPageSize"] = "16k"
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    // material 的传递依赖，显式声明以固定到已缓存版本（实际使用到的类由 R8 裁剪）
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    // 模板轮播（横向堆叠卡片）。它本来就是 material 的传递依赖，显式声明以固定到已缓存版本
    implementation("androidx.viewpager2:viewpager2:1.0.0")
    implementation("org.opencv:opencv:4.12.0")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}
