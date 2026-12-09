@file:Suppress("UNUSED_VARIABLE")
@file:OptIn(io.github.vinceglb.filekit.ExperimentalFileKitApi::class)

package io.github.vinceglb.filekit.dialogs.compose

import androidx.compose.runtime.Composable
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitDialogException
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings

@Composable
private fun CompileWebFileSaverCallShapes() {
    val settings = FileKitDialogSettings.createDefault()
    val legacy = rememberFileSaverLauncher(settings) { _: PlatformFile? -> }
    val explicit = rememberFileSaverLauncher(
        dialogSettings = settings,
        onError = { _: FileKitDialogException -> },
        onResult = { _: PlatformFile? -> },
    )

    legacy.launch(suggestedName = "report", defaultExtension = "pdf")
    explicit.launch(
        suggestedName = "report",
        defaultExtension = "pdf",
        allowedExtensions = setOf("pdf", "txt"),
    )
}
