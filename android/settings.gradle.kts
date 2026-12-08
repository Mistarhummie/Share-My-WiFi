pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "share-my-wifi-android"

include(":app")
// The same security core the tests run against, built straight from the repository root.
include(":gateway-core")
project(":gateway-core").projectDir = file("../gateway-core")
