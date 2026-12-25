plugins {
    id("com.android.application")
}

android {
    namespace = "io.github.etapurge"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.etapurge"
        minSdk = 34
        targetSdk = 35
        versionCode = 36
        versionName = "1.8.1"
    }

    val releaseStoreFile = System.getenv("ETAPURGE_KEYSTORE")
    signingConfigs {
        if (!releaseStoreFile.isNullOrBlank()) {
            create("release") {
                storeFile = file(releaseStoreFile)
                storePassword = System.getenv("ETAPURGE_STORE_PASSWORD")
                keyAlias = System.getenv("ETAPURGE_KEY_ALIAS")
                keyPassword = System.getenv("ETAPURGE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            // 本模块依赖 DexKit 与框架反射，不混淆、不裁剪，保证入口与 JNI 类完整。
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            // 合并 Xposed 模块声明，避免后续启用裁剪时丢失入口描述。
            merges += "META-INF/xposed/*"
        }
        jniLibs {
            // false => libs 仍从 APK 解压到 lib 目录，便于我们按需 dlopen libdexkit.so。
            useLegacyPackaging = true
        }
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("io.github.libxposed:service:102.0.0")
    implementation("org.luckypray:dexkit:2.3.1")
    implementation("com.google.flatbuffers:flatbuffers-java:23.5.26")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.0.21")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.2")
}
