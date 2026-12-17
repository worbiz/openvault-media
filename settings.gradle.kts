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

rootProject.name = "openvault-media"

include(
    "core-domain",
    "vault",
    "engine-ytdlp",
    "media-transcode",
    "metadata",
    "export",
    "app-desktop",
    "app-android",
)
