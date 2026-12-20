pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // libadb-android 及其 spake2-android 依赖发布在 JitPack
        maven { url = uri("https://jitpack.io") }
        // EdgeVDB 发布在 GitHub Packages，需 gpr.user/gpr.token（配到项目外 ~/.gradle/gradle.properties，勿提交进仓库）
        maven {
            url = uri("https://maven.pkg.github.com/XformAI/EDGEVDB")
            credentials {
                username = providers.gradleProperty("gpr.user").orNull ?: System.getenv("GPR_USER")
                password = providers.gradleProperty("gpr.token").orNull ?: System.getenv("GPR_TOKEN")
            }
        }
    }
}

rootProject.name = "我的AI"
include(":app")
