pluginManagement {
    repositories {
        google()
        // Maven Central rate limits this host; the mirror is Google's official copy and gradle/verification-metadata.xml pins every checksum.
        maven { name = "mavenCentralGoogleMirror"; url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // Maven Central rate limits this host; the mirror is Google's official copy and gradle/verification-metadata.xml pins every checksum.
        maven { name = "mavenCentralGoogleMirror"; url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        mavenCentral()
        ivy {
            name = "sherpaOnnxGitHubReleases"
            url = uri("https://github.com/k2-fsa/sherpa-onnx/releases/download")
            patternLayout {
                artifact("v[revision]/[artifact]-[revision].[ext]")
            }
            metadataSources { artifact() }
        }
    }
}

rootProject.name = "BabbleScribe"
include(":app")
