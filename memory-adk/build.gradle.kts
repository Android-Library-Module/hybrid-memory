plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "io.yuanbao.memory.adk"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

// ADK 只作为编译期契约：宿主 App 自己提供实际版本，核心库零云端/零框架绑定。
val adkVersion = providers.gradleProperty("HYBRID_MEMORY_ADK_VERSION").getOrElse("0.1.0")
val genaiVersion = providers.gradleProperty("HYBRID_MEMORY_GENAI_VERSION").getOrElse("1.0.0")

dependencies {
    api(project(":memory-core"))

    implementation(libs.kotlinx.coroutines.core)
    compileOnly("com.google.adk:google-adk:$adkVersion")
    compileOnly("com.google.genai:google-genai:$genaiVersion")
    compileOnly(libs.rxjava)
    compileOnly(libs.guava)
}
