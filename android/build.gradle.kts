plugins {
    id("com.android.application") version "8.3.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.23" apply false
}

// Keep Gradle intermediates outside OneDrive sync to avoid Windows file-lock errors
if (rootDir.absolutePath.contains("OneDrive", ignoreCase = true)) {
    val localAppData = System.getenv("LOCALAPPDATA")
    if (!localAppData.isNullOrBlank()) {
        subprojects {
            layout.buildDirectory.set(file("$localAppData/SwiftDeskGradleBuild/${project.name}"))
        }
    }
}
