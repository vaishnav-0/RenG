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
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        val localRentile = mavenLocal {
            content {
                includeVersionByRegex("com\\.rohittp\\.rentile", ".*", ".*-local.*")
            }
        }
        val remoteRentile = maven {
            name = "Rentile"
            url = uri("https://maven.rohittp.com")
            content {
                excludeVersionByRegex("com\\.rohittp\\.rentile", ".*", ".*-local.*")
            }
        }
        exclusiveContent {
            forRepositories(localRentile, remoteRentile)
            filter {
                includeGroup("com.rohittp.rentile")
            }
        }
        google()
        mavenCentral()
        maven {
            url = uri("https://redirector.kotlinlang.org/maven/compose-dev")
            content {
                includeGroup("org.jetbrains.skiko")
            }
        }
    }
}

rootProject.name = "RenG"
include(":kmp")
include(":web-demo")
include(":web-tile-worker")
