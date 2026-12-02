@file:OptIn(io.github.vinceglb.filekit.ExperimentalFileKitApi::class)

package io.github.vinceglb.filekit.dialogs.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import io.github.vinceglb.filekit.ExperimentalFileKitApi
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitDialogException
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.openFileSaver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Creates and remembers a [SaverResultLauncher] for saving a file on the web.
 * The browser save picker requires this launcher to be called from a user action.
 *
 * @param dialogSettings Ignored on web.
 * @param onResult Callback invoked with the save destination, or null if cancelled.
 * @return A [SaverResultLauncher] that can be used to launch the saver.
 */
@ExperimentalFileKitApi
@Composable
public fun rememberFileSaverLauncher(
    dialogSettings: FileKitDialogSettings,
    onResult: (PlatformFile?) -> Unit,
): SaverResultLauncher = rememberFileSaverLauncher(
    dialogSettings = dialogSettings,
    onError = {},
    onResult = onResult,
)

/**
 * Creates and remembers a [SaverResultLauncher] for saving a file on the web.
 * The browser save picker requires this launcher to be called from a user action.
 *
 * @param dialogSettings Ignored on web.
 * @param onError Callback invoked when the browser save operation cannot complete. It is not invoked for cancellation.
 * @param onResult Callback invoked with the save destination, or null if cancelled.
 * @return A [SaverResultLauncher] that can be used to launch the saver.
 */
@ExperimentalFileKitApi
@Composable
public fun rememberFileSaverLauncher(
    dialogSettings: FileKitDialogSettings,
    onError: (FileKitDialogException) -> Unit,
    onResult: (PlatformFile?) -> Unit,
): SaverResultLauncher {
    val coroutineScope = rememberCoroutineScope()
    val stableDialogSettings = rememberStableDialogSettings(dialogSettings)
    val currentDialogSettings by rememberUpdatedState(stableDialogSettings)
    val currentOnError by rememberUpdatedState(onError)
    val currentOnResult by rememberUpdatedState(onResult)

    return remember {
        SaverResultLauncher { suggestedName, defaultExtension, allowedExtensions, directory ->
            // The browser requires showSaveFilePicker() to be invoked within the user activation.
            coroutineScope.launchWebFileSaverOperation {
                runDialogOperation(
                    operation = {
                        FileKit.openFileSaver(
                            suggestedName = suggestedName,
                            defaultExtension = defaultExtension,
                            allowedExtensions = allowedExtensions,
                            directory = directory,
                            dialogSettings = currentDialogSettings,
                        )
                    },
                    onError = currentOnError,
                    onResult = currentOnResult,
                )
            }
        }
    }
}

internal fun CoroutineScope.launchWebFileSaverOperation(
    operation: suspend () -> Unit,
): Job = launch(start = CoroutineStart.UNDISPATCHED) {
    operation()
}
