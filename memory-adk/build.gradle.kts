plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "io.yuanbao.memory.adk"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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

    // 插桩测试需要真实运行时：ADK / genai / RxJava / Guava 在测试 APK 里必须是 implementation。
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.core)
    // google-adk 的传递依赖是整套云栈（bigquery / arrow / docker-java / mcp …），
    // 塞进测试 APK 会重复类 + 体积爆炸；这里只要 Session/Event/MemoryEntry 真正用到的运行时：
    // 非传递地拿 adk/genai 本体，Jackson 与 Guava/RxJava 显式给。
    androidTestImplementation("com.google.adk:google-adk:$adkVersion") { isTransitive = false }
    androidTestImplementation("com.google.genai:google-genai:$genaiVersion") { isTransitive = false }
    androidTestImplementation("com.fasterxml.jackson.core:jackson-databind:2.20.2")
    androidTestImplementation("com.fasterxml.jackson.core:jackson-annotations:2.20")
    androidTestImplementation("com.fasterxml.jackson.datatype:jackson-datatype-jdk8:2.20.2")
    androidTestImplementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.20.2")
    androidTestImplementation("com.google.auto.value:auto-value-annotations:1.11.1")
    androidTestImplementation("org.jspecify:jspecify:1.0.0")
    androidTestImplementation(libs.rxjava)
    androidTestImplementation(libs.guava)
}
