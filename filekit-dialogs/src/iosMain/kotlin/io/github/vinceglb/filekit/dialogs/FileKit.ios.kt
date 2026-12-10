package io.github.vinceglb.filekit.dialogs

import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.dialogs.FileKitDialog.activeDismissDelegates
import io.github.vinceglb.filekit.dialogs.FileKitDialog.cameraControllerDelegate
import io.github.vinceglb.filekit.dialogs.FileKitDialog.documentPickerDelegate
import io.github.vinceglb.filekit.dialogs.FileKitDialog.phPickerDelegate
import io.github.vinceglb.filekit.dialogs.FileKitDialog.phPickerDismissDelegate
import io.github.vinceglb.filekit.dialogs.util.CameraControllerDelegate
import io.github.vinceglb.filekit.dialogs.util.CameraPresenterWindow
import io.github.vinceglb.filekit.dialogs.util.DocumentPickerDelegate
import io.github.vinceglb.filekit.dialogs.util.PhPickerDelegate
import io.github.vinceglb.filekit.dialogs.util.PhPickerDismissDelegate
import io.github.vinceglb.filekit.dialogs.util.PickerDismissDelegate
import io.github.vinceglb.filekit.path
import io.github.vinceglb.filekit.startAccessingSecurityScopedResource
import io.github.vinceglb.filekit.stopAccessingSecurityScopedResource
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.Foundation.temporaryDirectory
import platform.Foundation.writeToURL
import platform.Photos.PHPhotoLibrary.Companion.sharedPhotoLibrary
import platform.PhotosUI.PHPickerConfiguration
import platform.PhotosUI.PHPickerConfigurationAssetRepresentationModeAutomatic
import platform.PhotosUI.PHPickerConfigurationAssetRepresentationModeCompatible
import platform.PhotosUI.PHPickerConfigurationAssetRepresentationModeCurrent
import platform.PhotosUI.PHPickerFilter
import platform.PhotosUI.PHPickerResult
import platform.PhotosUI.PHPickerViewController
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIDevice
import platform.UIKit.UIDocumentInteractionController
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.UIImagePickerController
import platform.UIKit.UIImagePickerControllerCameraDevice
import platform.UIKit.UIImagePickerControllerSourceType
import platform.UIKit.UISceneActivationStateForegroundActive
import platform.UIKit.UIUserInterfaceIdiomPad
import platform.UIKit.UIViewController
import platform.UIKit.UIWindowScene
import platform.UIKit.popoverPresentationController
import platform.UIKit.presentationController
import platform.UniformTypeIdentifiers.UTType
import platform.UniformTypeIdentifiers.UTTypeContent
import platform.UniformTypeIdentifiers.UTTypeFolder
import platform.UniformTypeIdentifiers.UTTypeImage
import platform.UniformTypeIdentifiers.UTTypeItem
import platform.UniformTypeIdentifiers.UTTypeMovie
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private object FileKitDialog {
    // Create a reference to the picker delegate to prevent it from being garbage collected
    lateinit var documentPickerDelegate: DocumentPickerDelegate
    lateinit var phPickerDelegate: PhPickerDelegate
    lateinit var phPickerDismissDelegate: PhPickerDismissDelegate
    lateinit var cameraControllerDelegate: CameraControllerDelegate

    // Retain each presentation's dismissal delegate until its coroutine finishes or is cancelled
    val activeDismissDelegates = mutableSetOf<PickerDismissDelegate>()
}

private suspend inline fun <T> suspendWithDismissDelegate(
    crossinline block: (
        continuation: CancellableContinuation<T>,
        attachDismissDelegate: (UIViewController, () -> Unit) -> Unit,
    ) -> Unit,
): T {
    var dismissDelegate: PickerDismissDelegate? = null
    return try {
        suspendCancellableCoroutine { continuation ->
            block(continuation) { controller, onDismissed ->
                val delegate = PickerDismissDelegate(onDismissed = onDismissed)
                dismissDelegate = delegate
                activeDismissDelegates.add(delegate)
                controller.presentationController?.delegate = delegate
            }
        }
    } finally {
        dismissDelegate?.let { activeDismissDelegates.remove(it) }
    }
}

private fun <T> CancellableContinuation<T>.resumeIfActive(value: T) {
    if (isActive) {
        resume(value)
    }
}

internal actual suspend fun FileKit.platformOpenFilePicker(
    type: FileKitType,
    mode: PickerMode,
    directory: PlatformFile?,
    dialogSettings: FileKitDialogSettings,
): Flow<FileKitPickerState<List<PlatformFile>>> = when (type) {
    // Use PHPickerViewController for images and videos
    is FileKitType.Image,
    is FileKitType.Video,
    is FileKitType.ImageAndVideo,
    -> callPhPicker(
        mode = mode,
        type = type,
        dialogSettings = dialogSettings,
    )

    // Use UIDocumentPickerViewController for other types
    else -> flow {
        val picked = callPicker(
            mode = when (mode) {
                is PickerMode.Single -> Mode.Single
                is PickerMode.Multiple -> Mode.Multiple
            },
            contentTypes = type.contentTypes,
            directory = directory,
            dialogSettings = dialogSettings,
        )?.map { PlatformFile(it) }

        if (picked.isNullOrEmpty()) {
            emit(FileKitPickerState.Cancelled)
        } else {
            emit(FileKitPickerState.Completed(picked))
        }
    }
}

/**
 * Opens a directory picker dialog.
 *
 * @param directory The initial directory. Supported on desktop platforms.
 * @param dialogSettings Platform-specific settings for the dialog.
 * @return The picked directory as a [PlatformFile], or null if canceled.
 */
public actual suspend fun FileKit.openDirectoryPicker(
    directory: PlatformFile?,
    dialogSettings: FileKitDialogSettings,
): PlatformFile? = callPicker(
    mode = Mode.Directory,
    contentTypes = listOf(UTTypeFolder),
    directory = directory,
    dialogSettings = dialogSettings,
)?.firstOrNull()?.let { PlatformFile(it) }

/**
 * Opens a file saver dialog.
 *
 * @param suggestedName The suggested name for the file.
 * @param defaultExtension The default file extension without the dot.
 * @param allowedExtensions Allowed file extensions for the native save dialog. Ignored on iOS.
 * @param directory The initial directory. Supported on desktop platforms.
 * @param dialogSettings Platform-specific settings for the dialog.
 * @return The path where the file should be saved as a [PlatformFile], or null if canceled.
 */
@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun FileKit.platformOpenFileSaver(
    suggestedName: String,
    defaultExtension: String?,
    allowedExtensions: Set<String>?,
    directory: PlatformFile?,
    dialogSettings: FileKitDialogSettings,
): PlatformFile? = withContext(Dispatchers.Main) {
    suspendWithDismissDelegate { continuation, attachDismissDelegate ->
        // Create a picker delegate
        documentPickerDelegate = DocumentPickerDelegate(
            onFilesPicked = { urls ->
                val file = urls.firstOrNull()?.let { nsUrl ->
                    // UIDocumentPickerViewController(forExportingURLs) creates an empty file at the
                    // specified URL. We remove it to keep consistency with the other platforms.
                    nsUrl.startAccessingSecurityScopedResource()
                    NSFileManager.defaultManager.removeItemAtURL(nsUrl, null)
                    nsUrl.stopAccessingSecurityScopedResource()

                    // Return the file as a PlatformFile
                    PlatformFile(nsUrl)
                }
                continuation.resumeIfActive(file)
            },
            onPickerCancelled = {
                continuation.resumeIfActive(null)
            },
        )

        // the suggestedName cannot include "/" because the OS interprets it as a directory separator.
        // However, "Files" renders ":" as "/", so we can just use ":" and the user will see "/".
        val sanitizedSuggestedName = suggestedName.replace("/", ":")
        val normalizedDefaultExtension = normalizeFileSaverExtension(defaultExtension)
        val fileName = buildFileSaverSuggestedName(
            suggestedName = sanitizedSuggestedName,
            extension = normalizedDefaultExtension,
        )

        val presenter = requireAppleDialogResource(
            resource = dialogSettings.presenterViewController(),
            failureMessage = "No active view controller is available to present the file saver.",
        )

        // Get the fileManager
        val fileManager = NSFileManager.defaultManager

        // Get the temporary directory
        val fileComponents = requireAppleDialogResource(
            resource = fileManager.temporaryDirectory.pathComponents?.plus(fileName),
            failureMessage = "Failed to prepare a temporary file path for saving.",
        )

        // Create a file URL
        val fileUrl = requireAppleDialogResource(
            resource = NSURL.fileURLWithPathComponents(fileComponents),
            failureMessage = "Failed to create a temporary file URL for saving.",
        )

        // Write an empty string to the file to ensure it exists
        val emptyData = NSData()
        requireAppleDialogCondition(
            satisfied = emptyData.writeToURL(fileUrl, true),
            failureMessage = "Failed to write the temporary file for saving.",
        )

        // Create a picker controller
        val pickerController = UIDocumentPickerViewController(
            forExportingURLs = listOf(fileUrl),
        )

        // Set the initial directory
        directory?.let { pickerController.directoryURL = NSURL.fileURLWithPath(it.path) }

        // Assign the delegate to the picker controller
        pickerController.delegate = documentPickerDelegate
        attachDismissDelegate(pickerController) { continuation.resumeIfActive(null) }

        // Present the picker controller
        presenter.presentViewController(
            pickerController,
            animated = true,
            completion = null,
        )
    }
}

internal fun <T : Any> requireAppleDialogResource(
    resource: T?,
    failureMessage: String,
): T = resource ?: throw FileKitDialogException(failureMessage)

internal fun requireAppleDialogCondition(
    satisfied: Boolean,
    failureMessage: String,
) {
    if (!satisfied) {
        throw FileKitDialogException(failureMessage)
    }
}

/**
 * Opens a camera picker dialog.
 *
 * @param type The type of media to capture (Image or Video).
 * @param cameraFacing The camera facing (System, Back or Front).
 * @param destinationFile The file where the captured media will be saved.
 * @param openCameraSettings Platform-specific settings for the camera.
 * @return The saved file as a [PlatformFile], or null if canceled.
 * @throws FileKitDialogException When a valid camera operation cannot start or complete.
 */
public actual suspend fun FileKit.openCameraPicker(
    type: FileKitCameraType,
    cameraFacing: FileKitCameraFacing,
    destinationFile: PlatformFile,
    openCameraSettings: FileKitOpenCameraSettings,
): PlatformFile? {
    val image = withContext(Dispatchers.Main) {
        val cameraSource = UIImagePickerControllerSourceType.UIImagePickerControllerSourceTypeCamera
        val requestedCamera = when (cameraFacing) {
            FileKitCameraFacing.Front -> {
                AppleCameraDeviceRequest(
                    device = UIImagePickerControllerCameraDevice.UIImagePickerControllerCameraDeviceFront,
                    available = UIImagePickerController.isCameraDeviceAvailable(
                        UIImagePickerControllerCameraDevice.UIImagePickerControllerCameraDeviceFront,
                    ),
                    unavailableMessage = "The requested front camera is not available on this device.",
                )
            }

            FileKitCameraFacing.Back -> {
                AppleCameraDeviceRequest(
                    device = UIImagePickerControllerCameraDevice.UIImagePickerControllerCameraDeviceRear,
                    available = UIImagePickerController.isCameraDeviceAvailable(
                        UIImagePickerControllerCameraDevice.UIImagePickerControllerCameraDeviceRear,
                    ),
                    unavailableMessage = "The requested rear camera is not available on this device.",
                )
            }

            FileKitCameraFacing.System -> {
                null
            }
        }
        val presenterWindow = when (openCameraSettings.presenter) {
            null -> CameraPresenterWindow()
            else -> null
        }
        try {
            val presentation = prepareAppleCameraPresentation(
                sourceAvailable = UIImagePickerController.isSourceTypeAvailable(cameraSource),
                presenter = openCameraSettings.presenter ?: presenterWindow?.attach(),
                requestedCamera = requestedCamera,
            )

            suspendWithDismissDelegate<UIImage?> { continuation, attachDismissDelegate ->
                cameraControllerDelegate = CameraControllerDelegate(
                    onImagePicked = { image ->
                        try {
                            continuation.resumeIfActive(
                                requireAppleCameraImage(image),
                            )
                        } catch (failure: FileKitDialogException) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(failure)
                            }
                        }
                    },
                    onPickerCancelled = { continuation.resumeIfActive(null) },
                )

                val pickerController = UIImagePickerController()
                pickerController.sourceType = cameraSource
                pickerController.delegate = cameraControllerDelegate
                attachDismissDelegate(pickerController) { continuation.resumeIfActive(null) }

                presentation.cameraDevice?.let { pickerController.cameraDevice = it }

                presentation.presenter.presentViewController(
                    pickerController,
                    animated = true,
                    completion = null,
                )
            }
        } finally {
            presenterWindow?.detach()
        }
    } ?: return null

    // Encode and write off the main thread: JPEG encoding a full-resolution photo
    // at quality 1.0 is expensive and used to freeze the UI right after the capture
    return withContext(Dispatchers.IO) {
        completeAppleCameraCapture(
            image = image,
            destinationFile = destinationFile,
            encodeImage = { capturedImage -> UIImageJPEGRepresentation(capturedImage, 1.0) },
            writeImage = { imageData, fileUrl -> imageData.writeToURL(fileUrl, true) },
        )
    }
}

internal data class AppleCameraDeviceRequest(
    val device: UIImagePickerControllerCameraDevice,
    val available: Boolean,
    val unavailableMessage: String,
)

internal data class AppleCameraPresentation(
    val presenter: UIViewController,
    val cameraDevice: UIImagePickerControllerCameraDevice?,
)

internal fun prepareAppleCameraPresentation(
    sourceAvailable: Boolean,
    presenter: UIViewController?,
    requestedCamera: AppleCameraDeviceRequest?,
): AppleCameraPresentation {
    requireAppleDialogCondition(
        satisfied = sourceAvailable,
        failureMessage = "The camera is not available on this device.",
    )
    val availablePresenter = requireAppleDialogResource(
        resource = presenter,
        failureMessage = "No active view controller is available to present the camera.",
    )
    requestedCamera?.let { request ->
        requireAppleDialogCondition(
            satisfied = request.available,
            failureMessage = request.unavailableMessage,
        )
    }

    return AppleCameraPresentation(
        presenter = availablePresenter,
        cameraDevice = requestedCamera?.device,
    )
}

internal fun completeAppleCameraCapture(
    image: UIImage,
    destinationFile: PlatformFile,
    encodeImage: (UIImage) -> NSData?,
    writeImage: (NSData, NSURL) -> Boolean,
): PlatformFile {
    val imageData = requireAppleDialogResource(
        resource = encodeImage(image),
        failureMessage = "Failed to encode the captured image.",
    )
    val fileUrl = NSURL.fileURLWithPath(destinationFile.path)
    requireAppleDialogCondition(
        satisfied = writeImage(imageData, fileUrl),
        failureMessage = "Failed to write the captured image to its destination.",
    )
    return destinationFile
}

internal fun requireAppleCameraImage(image: UIImage?): UIImage = requireAppleDialogResource(
    resource = image,
    failureMessage = "The camera completed without returning a captured image.",
)

/**
 * Shares a file using the iOS share sheet.
 *
 * @param file The file to share.
 * @param shareSettings Platform-specific settings for sharing.
 * @throws FileKitDialogException When the share sheet cannot be presented or the selected activity reports an error.
 */
@OptIn(ExperimentalForeignApi::class)
public actual suspend fun FileKit.shareFile(
    file: PlatformFile,
    shareSettings: FileKitShareSettings,
) {
    shareFile(
        files = listOf(file),
        shareSettings = shareSettings,
    )
}

/**
 * Shares multiple files using the iOS share sheet.
 *
 * @param files The list of files to share.
 * @param shareSettings Platform-specific settings for sharing.
 * @throws FileKitDialogException When the share sheet cannot be presented or the selected activity reports an error.
 */
@OptIn(ExperimentalForeignApi::class)
public actual suspend fun FileKit.shareFile(
    files: List<PlatformFile>,
    shareSettings: FileKitShareSettings,
) {
    if (files.isEmpty()) return

    val viewController = requireAppleSharePresenter(shareSettings.presenterViewController())

    files.forEach { it.startAccessingSecurityScopedResource() }
    // Ensure we always pass a file URL to the activity items; otherwise iOS may treat the
    // provided value as plain text and share the path string instead of the actual file.
    val activityItems = files.map { NSURL.fileURLWithPath(it.path) }

    val shareVC = UIActivityViewController(activityItems, null)

    if (isIpad()) {
        // iPad need sourceView for show
        shareVC.popoverPresentationController?.apply {
            sourceView = viewController.view
            sourceRect = viewController.view.center.useContents { CGRectMake(x, y, 0.0, 0.0) }
            permittedArrowDirections = 0uL
        }
    }

    shareSettings.addOptionUIActivityViewController(shareVC)

    suspendCancellableCoroutine { continuation ->
        shareVC.setCompletionWithItemsHandler { _, _, _, error ->
            files.forEach { it.stopAccessingSecurityScopedResource() }
            if (continuation.isActive) {
                val failure = appleShareCompletionFailure(error)
                if (failure == null) {
                    continuation.resume(Unit)
                } else {
                    continuation.resumeWithException(failure)
                }
            }
        }

        viewController.presentViewController(
            viewControllerToPresent = shareVC,
            animated = true,
            completion = null,
        )
    }
}

internal fun requireAppleSharePresenter(presenter: UIViewController?): UIViewController = presenter
    ?: throw FileKitDialogException("No active view controller is available to present the share sheet.")

internal class AppleShareExceptionCause(
    val error: NSError,
) : Exception(error.localizedDescription)

internal fun appleShareCompletionFailure(error: NSError?): FileKitDialogException? = error?.let {
    FileKitDialogException(
        message = "The share operation failed: ${it.localizedDescription}",
        cause = AppleShareExceptionCause(it),
    )
}

/**
 * Opens a file with the default application associated with its file type.
 *
 * @param file The file to open.
 * @param openFileSettings Platform-specific settings for opening the file.
 */
@OptIn(ExperimentalForeignApi::class)
public actual fun FileKit.openFileWithDefaultApplication(
    file: PlatformFile,
    openFileSettings: FileKitOpenFileSettings,
) {
    // Try to open with the system's default app first
    val opened = UIApplication.sharedApplication.openURL(file.nsUrl)

    // If that fails, fall back to document interaction controller
    if (!opened) {
        val documentController = UIDocumentInteractionController()
        documentController.URL = file.nsUrl

        // Get the root view controller from the key window
        val rootViewController = UIApplication.sharedApplication.keyWindow?.rootViewController

        if (rootViewController != null) {
            // Present the options menu to let user choose how to open
            documentController.presentOptionsMenuFromRect(
                rect = rootViewController.view.bounds,
                inView = rootViewController.view,
                animated = true,
            )
        }
    }
}

private fun isIpad(): Boolean {
    val device = UIDevice.currentDevice
    return device.userInterfaceIdiom == UIUserInterfaceIdiomPad
}

private fun activeAppleViewController(): UIViewController? =
    UIApplication.sharedApplication.topMostViewController()

private fun FileKitDialogSettings.presenterViewController(
    activeViewController: () -> UIViewController? = ::activeAppleViewController,
): UIViewController? = presenter ?: activeViewController()

private fun FileKitShareSettings.presenterViewController(): UIViewController? =
    presenter ?: UIApplication.sharedApplication.topMostViewController()

private suspend fun callPicker(
    mode: Mode,
    contentTypes: List<UTType>,
    directory: PlatformFile?,
    dialogSettings: FileKitDialogSettings,
): List<NSURL>? = withContext(Dispatchers.Main) {
    suspendWithDismissDelegate { continuation, attachDismissDelegate ->
        // Create a picker delegate
        documentPickerDelegate = DocumentPickerDelegate(
            onFilesPicked = { urls -> continuation.resumeIfActive(urls) },
            onPickerCancelled = { continuation.resumeIfActive(null) },
        )

        // Create a picker controller
        val pickerController = UIDocumentPickerViewController(forOpeningContentTypes = contentTypes)

        // Set the initial directory
        directory?.let { pickerController.directoryURL = NSURL.fileURLWithPath(it.path) }

        // Set up the picker mode
        pickerController.allowsMultipleSelection = mode == Mode.Multiple

        // Assign the delegate to the picker controller
        pickerController.delegate = documentPickerDelegate
        attachDismissDelegate(pickerController) { continuation.resumeIfActive(null) }

        // Present the picker controller
        presentApplePickerController(
            dialogSettings = dialogSettings,
            controller = pickerController,
            operation = if (mode == Mode.Directory) {
                ApplePickerPresentationOperation.Directory
            } else {
                ApplePickerPresentationOperation.Document
            },
        )
    }
}

private suspend fun getPhPickerResults(
    mode: PickerMode,
    type: FileKitType,
    dialogSettings: FileKitDialogSettings,
): List<PHPickerResult> = suspendCancellableCoroutine { continuation ->
    // Create a picker delegate
    phPickerDelegate = PhPickerDelegate(onFilesPicked = continuation::resumeIfActive)
    phPickerDismissDelegate = PhPickerDismissDelegate(onFilesPicked = continuation::resumeIfActive)

    // Define configuration
    val configuration = PHPickerConfiguration(sharedPhotoLibrary())

    // Number of medias to select
    configuration.selectionLimit = when (mode) {
        is PickerMode.Multiple -> mode.maxItems?.toLong() ?: 0
        PickerMode.Single -> 1
    }

    configuration.preferredAssetRepresentationMode = when (dialogSettings.assetRepresentationMode) {
        FileKitAssetRepresentationMode.Automatic -> PHPickerConfigurationAssetRepresentationModeAutomatic
        FileKitAssetRepresentationMode.Current -> PHPickerConfigurationAssetRepresentationModeCurrent
        FileKitAssetRepresentationMode.Compatible -> PHPickerConfigurationAssetRepresentationModeCompatible
    }

    // Filter configuration
    configuration.filter = when (type) {
        is FileKitType.Image -> PHPickerFilter.imagesFilter

        is FileKitType.Video -> PHPickerFilter.videosFilter

        is FileKitType.ImageAndVideo -> PHPickerFilter.anyFilterMatchingSubfilters(
            listOf(
                PHPickerFilter.imagesFilter,
                PHPickerFilter.videosFilter,
            ),
        )

        else -> throw IllegalArgumentException("Unsupported type: $type")
    }

    // Create a picker controller
    val controller = PHPickerViewController(configuration = configuration)
    controller.delegate = phPickerDelegate
    controller.presentationController?.delegate = phPickerDismissDelegate

    // Present the picker controller
    presentApplePickerController(
        dialogSettings = dialogSettings,
        controller = controller,
        operation = ApplePickerPresentationOperation.PhotoOrVideo,
    )
}

internal enum class ApplePickerPresentationOperation {
    Document,
    PhotoOrVideo,
    Directory,
}

internal fun presentApplePickerController(
    dialogSettings: FileKitDialogSettings,
    controller: UIViewController,
    operation: ApplePickerPresentationOperation,
    activeViewController: () -> UIViewController? = ::activeAppleViewController,
) {
    val presenter = dialogSettings.presenterViewController(activeViewController)
    if (presenter == null) {
        if (operation != ApplePickerPresentationOperation.Directory) {
            throw FileKitPickerException("No active view controller is available to present the file picker.")
        }
        throw FileKitDialogException("No active view controller is available to present the directory picker.")
    }

    presenter.presentViewController(
        controller,
        animated = true,
        completion = null,
    )
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun callPhPicker(
    mode: PickerMode,
    type: FileKitType,
    dialogSettings: FileKitDialogSettings,
): Flow<FileKitPickerState<List<PlatformFile>>> = channelFlow {
    // Fetch picker results on Main
    val pickerResults = withContext(Dispatchers.Main) {
        getPhPickerResults(mode, type, dialogSettings)
    }

    if (pickerResults.isEmpty()) {
        send(FileKitPickerState.Cancelled)
        return@channelFlow
    }

    send(FileKitPickerState.Started(pickerResults.size))

    val fileManager = NSFileManager.defaultManager
    val tempRoot = fileManager.temporaryDirectory
        .URLByAppendingPathComponent(NSUUID().UUIDString)
        ?: throw FileKitPickerException("Failed to create a temporary directory for the selected files.")
    requireApplePickerOperation(
        message = "Failed to create a temporary directory for the selected files.",
    ) { error ->
        fileManager.createDirectoryAtURL(
            url = tempRoot,
            withIntermediateDirectories = true,
            attributes = null,
            error = error,
        )
    }

    // Pre-allocated array to preserve selection order
    val orderedFiles = arrayOfNulls<PlatformFile>(pickerResults.size)
    val lock = Mutex()
    var failure: FileKitPickerException? = null

    // Launch a child coroutine for every copy, preserving the index
    pickerResults
        .mapIndexed { index, result ->
            launch(Dispatchers.IO) {
                try {
                    val src = suspendCancellableCoroutine<NSURL> { cont ->
                        result.itemProvider.loadFileRepresentationForTypeIdentifier(
                            when (type) {
                                is FileKitType.Image -> UTTypeImage.identifier
                                is FileKitType.Video -> UTTypeMovie.identifier
                                is FileKitType.ImageAndVideo -> UTTypeContent.identifier
                                else -> error("Unsupported type $type")
                            },
                        ) { url, error ->
                            when {
                                error != null -> {
                                    cont.resumeWithException(
                                        applePickerFailure(
                                            message = "Failed to load the selected file representation.",
                                            error = error,
                                        ),
                                    )
                                }

                                url == null -> {
                                    cont.resumeWithException(
                                        FileKitPickerException("The selected file could not be resolved."),
                                    )
                                }

                                else -> {
                                    // Must copy the URL here because it becomes invalid outside the loadFileRepresentationForTypeIdentifier callback scope
                                    runCatching {
                                        copyToTempFile(
                                            fileManager = fileManager,
                                            url = url,
                                            id = tempRoot.lastPathComponent!!,
                                            index = index,
                                        )
                                    }.onSuccess(cont::resume)
                                        .onFailure { cont.resumeWithException(it) }
                                }
                            }
                        }
                    }

                    lock.withLock {
                        if (failure != null) return@launch

                        // Insert at the original index to preserve selection order
                        orderedFiles[index] = PlatformFile(src)
                        send(FileKitPickerState.Progress(orderedFiles.filterNotNull(), pickerResults.size))
                    }
                } catch (pickerFailure: FileKitPickerException) {
                    lock.withLock {
                        if (failure == null) {
                            failure = pickerFailure
                        }
                    }
                }
            }
        }.joinAll()

    failure?.let {
        send(FileKitPickerState.Failed(it))
        return@channelFlow
    }

    val files = orderedFiles.filterNotNull()
    when {
        files.isEmpty() -> send(FileKitPickerState.Cancelled)
        else -> send(FileKitPickerState.Completed(files))
    }
}

private val FileKitType.contentTypes: List<UTType>
    get() = when (this) {
        is FileKitType.Image -> {
            listOf(UTTypeImage)
        }

        is FileKitType.Video -> {
            listOf(UTTypeMovie)
        }

        is FileKitType.ImageAndVideo -> {
            listOf(UTTypeImage, UTTypeMovie)
        }

        is FileKitType.File -> {
            extensions
                ?.mapNotNull { UTType.typeWithFilenameExtension(it) }
                .ifNullOrEmpty { listOf(UTTypeItem) }
        }
    }

private fun <R> List<R>?.ifNullOrEmpty(block: () -> List<R>): List<R> =
    if (this.isNullOrEmpty()) block() else this

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal fun copyToTempFile(
    fileManager: NSFileManager,
    url: NSURL,
    id: String,
    index: Int,
): NSURL {
    val fileName = url.lastPathComponent ?: "file"

    // Use a per-asset subdirectory so lastPathComponent stays unchanged.
    val directoryComponents = fileManager.temporaryDirectory.pathComponents
        ?.plus(id)
        ?.plus(index.toString())
        ?: throw FileKitPickerException("Failed to resolve the temporary directory for the selected file.")

    val directoryUrl = NSURL.fileURLWithPathComponents(directoryComponents)
        ?: throw FileKitPickerException("Failed to create a temporary directory for the selected file.")

    requireApplePickerOperation(
        message = "Failed to create a temporary directory for the selected file.",
    ) { error ->
        fileManager.createDirectoryAtURL(
            url = directoryUrl,
            withIntermediateDirectories = true,
            attributes = null,
            error = error,
        )
    }

    val fileComponents = directoryComponents.plus(fileName)
    val fileUrl = NSURL.fileURLWithPathComponents(fileComponents)
        ?: throw FileKitPickerException("Failed to create a temporary URL for the selected file.")

    requireApplePickerOperation(
        message = "Failed to copy the selected file to a temporary location.",
    ) { error ->
        fileManager.copyItemAtURL(
            srcURL = url,
            toURL = fileUrl,
            error = error,
        )
    }

    return fileUrl
}

internal class ApplePickerExceptionCause(
    val error: NSError,
) : Exception(error.localizedDescription)

internal fun applePickerFailure(
    message: String,
    error: NSError?,
): FileKitPickerException = if (error == null) {
    FileKitPickerException(message)
} else {
    FileKitPickerException(message, ApplePickerExceptionCause(error))
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private inline fun requireApplePickerOperation(
    message: String,
    operation: (CPointer<ObjCObjectVar<NSError?>>) -> Boolean,
) {
    memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        if (!operation(error.ptr)) {
            throw applePickerFailure(message, error.value)
        }
    }
}

private fun UIApplication.topMostViewController(): UIViewController? {
    val keyWindow = this.connectedScenes
        .filterIsInstance<UIWindowScene>()
        .firstOrNull { it.activationState == UISceneActivationStateForegroundActive }
        ?.keyWindow

    var topController = keyWindow?.rootViewController
    while (topController?.presentedViewController != null) {
        topController = topController.presentedViewController
    }

    return topController
}

private enum class Mode {
    Single,
    Multiple,
    Directory,
}
