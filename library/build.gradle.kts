plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.adk.android.fallback"
    compileSdk = 35

    defaultConfig {
        // ML Kit GenAI Prompt API 要求 API 26+；只接 LiteRT-LM 时可自行下调
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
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

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // 公共 API 暴露 Flow / StateFlow / SharedFlow，因此协程必须是 api 依赖
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    // 传输层实现细节，不暴露给调用方
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // 纯 JVM 单测：Fake 引擎 + FakeHttpExecutor，不依赖 Android / ML Kit / LiteRT-LM
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    // android.jar 里的 org.json 只是 stub，JVM 单测需要真实实现
    testImplementation("org.json:json:20240303")
}