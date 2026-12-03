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
        google()
        mavenCentral()
    }
}

rootProject.name = "CurtainTranslator"

// Android modules need an installed SDK. Without one (or with -Pcurtain.android=false) only the
// Windows desktop app and the shared JVM target are configured, so desktop builds keep working.
val androidSdkDir: java.io.File? = run {
    val props = java.util.Properties()
    val local = file("local.properties")
    if (local.isFile) local.inputStream().use { props.load(it) }
    (props.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT"))
        ?.let { java.io.File(it) }
}
val androidOverride: Boolean? = providers.gradleProperty("curtain.android").orNull?.let { value ->
    when (value) {
        "true" -> true
        "false" -> false
        else -> throw GradleException("Invalid -Pcurtain.android=\"$value\": use true or false.")
    }
}
val androidEnabled: Boolean = androidOverride ?: (androidSdkDir?.isDirectory == true)
if (!androidEnabled) {
    logger.warn("Android SDK not found (or curtain.android=false): configuring the desktop app and shared JVM target only.")
}
gradle.beforeProject { extensions.extraProperties["curtainAndroid"] = androidEnabled }

include(":shared")
if (androidEnabled) include(":androidApp")
include(":desktopApp")
