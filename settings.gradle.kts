import java.io.FileInputStream
import java.util.Properties

pluginManagement {
    repositories {
        google()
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

val localProps = Properties().apply {
    val f = File(settingsDir, "local.properties")
    if (f.isFile) {
        FileInputStream(f).use { load(it) }
    }
}
val customBuildRoot = localProps.getProperty("fastvideo.buildDir")?.trim()?.takeIf { it.isNotEmpty() }
if (customBuildRoot != null) {
    buildCache {
        local {
            directory = File(customBuildRoot, "gradle-cache")
        }
    }
}

rootProject.name = "FastVideo"
include(":app")
