plugins {
    alias(libs.plugins.filekit.composeMultiplatformLibrary)
    alias(libs.plugins.vanniktech.mavenPublish)
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(libs.coil.compose)
            api(projects.filekitCore)

            // Align Compose UI and Skiko with the Compose Multiplatform version used by FileKit.
            // Coil can lag behind and pull an older Compose, which breaks the Skiko web runtime.
            implementation(libs.compose.foundation)
        }

        webMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
        }
    }
}
