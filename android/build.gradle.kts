plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
}

// Keep build output out of the OneDrive-synced source folder.
System.getenv("LOCALAPPDATA")?.let { local ->
    allprojects {
        layout.buildDirectory.set(file("$local/IRCam/android-build/${project.name}"))
    }
}
