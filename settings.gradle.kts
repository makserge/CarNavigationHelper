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
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // MapLibre and its small dependencies live in this folder, so the app builds offline
        maven {
            url = uri("$rootDir/maven-local")
            content {
                includeGroup("org.maplibre.gl")
                includeGroup("com.jakewharton.timber")
                includeModule("androidx.fragment", "fragment")
                includeModule("org.jetbrains.kotlinx", "kotlinx-coroutines-guava")
                includeModule("org.jetbrains.kotlin", "kotlin-stdlib-jdk8")
                includeModule("com.google.code.gson", "gson")
                includeModule("com.google.code.gson", "gson-parent")
                includeModule("org.jetbrains.kotlinx", "kotlinx-coroutines-bom")
                includeModule("org.jetbrains.kotlin", "kotlin-stdlib-jdk7")
                // Valhalla routing (offline), its model classes and JSON library
                includeGroup("io.github.rallista")
                includeModule("com.stadiamaps", "osrm-openapi")
                includeGroup("com.squareup.moshi")
                includeModule("org.jetbrains.kotlin", "kotlin-reflect")
                includeModule("com.squareup.okio", "okio-jvm")
            }
        }
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "Car Navigation Helper"
include(":app")
include(":library")
