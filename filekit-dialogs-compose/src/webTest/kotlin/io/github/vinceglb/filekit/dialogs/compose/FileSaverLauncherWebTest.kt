package io.github.vinceglb.filekit.dialogs.compose

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

class FileSaverLauncherWebTest {
    @Test
    fun launchWebFileSaverOperation_startsBeforeReturningToPreserveUserActivation() = runTest {
        var operationStarted = false

        val job = launchWebFileSaverOperation {
            operationStarted = true
            awaitCancellation()
        }

        assertTrue(operationStarted)
        job.cancel()
    }
}
