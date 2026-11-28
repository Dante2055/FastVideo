import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.1.20" apply false
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.isFile) {
        FileInputStream(f).use { load(it) }
    }
}
val customBuildRoot = localProps.getProperty("fastvideo.buildDir")?.trim()?.takeIf { it.isNotEmpty() }
if (customBuildRoot != null) {
    layout.buildDirectory.set(File(customBuildRoot, "root"))
    subprojects {
        layout.buildDirectory.set(File(customBuildRoot, name))
    }
}
