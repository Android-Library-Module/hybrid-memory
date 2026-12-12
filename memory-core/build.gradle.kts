plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
}

android {
    namespace = "io.yuanbao.memory"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        // AppSearch 的 EmbeddingPropertyConfig / Features 常量带
        // @RequiresOptIn(ERROR)，用编译参数统一放行，源码里不 import 实验性注解，
        // 这样 1.1.0 / 1.2.x 都能编译。
        freeCompilerArgs += listOf(
            "-opt-in=androidx.appsearch.app.ExperimentalAppSearchApi"
        )
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)

    // L2/L3/L4 结构化持久化
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // L1/L2 小索引 + 端侧语义检索（local-storage 完全离线）
    implementation(libs.androidx.appsearch)
    implementation(libs.androidx.appsearch.local.storage)

    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.guava)
    implementation(libs.guava)

    // 纯 JVM 单元测试（不依赖 Android 运行时）：衰减曲线 / 打包器 / 蒸馏器 / 转义。
    testImplementation(libs.junit)

    // 插桩测试（真机/模拟器）：验证 AppSearch 索引、压缩落库、召回与 forget 的真实行为。
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.core)
}

// Room schema 导出：迁移基线必须可审计，不能只躺在某个人的机器上。
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}
