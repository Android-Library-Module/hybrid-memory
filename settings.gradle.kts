pluginManagement {
    repositories {
        google()
        // Maven Central 在同一出口 IP 高频构建时会回 429（本轮 CI 就撞上了）。
        // 这个镜像由 Google 托管、内容与 Central 一致，放在前面做兜底，失败再回落到官方源。
        maven("https://maven-central.storage-download.googleapis.com/maven2/") {
            name = "mavenCentralMirror"
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/") {
            name = "mavenCentralMirror"
        }
        mavenCentral()
    }
}

rootProject.name = "hybrid-memory"
include(":memory-core")
include(":memory-adk")