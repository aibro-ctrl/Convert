pluginManagement {
    repositories {
        google()
        maven {
            url = uri("https://maven-central.storage-download.googleapis.com/maven2")
            content {
                excludeGroup("com.android.tools.build")
            }
        }
        maven { url = uri("https://maven.pkg.jetbrains.space/public/p/compose/dev") }
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven {
            url = uri("https://maven-central.storage-download.googleapis.com/maven2")
            content {
                excludeGroup("com.android.tools.build")
            }
        }
        maven { url = uri("https://maven.pkg.jetbrains.space/public/p/compose/dev") }
        mavenCentral()
        // JOGL/GlueGen (transitive dependencies of KCEF used by the desktop WebView) are not on Maven Central.
        maven { url = uri("https://jogamp.org/deployment/maven") }
    }
}

rootProject.name = "Convert"

include(":shared")
include(":backend")
include(":composeApp")
