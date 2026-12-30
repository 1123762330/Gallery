package org.fossify.gallery.helpers

import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.dialogs.SecurityDialog
import org.fossify.commons.helpers.PROTECTION_FINGERPRINT

/**
 * Verifies an existing gate lock cleanly:
 * - For Fingerprint on Android 9+ (API 28+), invokes the native system BiometricPrompt directly
 *   without showing Fossify Commons' intermediate "Open Biometric ID dialog" card behind it.
 * - For Pattern / PIN (or Android 8.x fallback), delegates to Fossify Commons' SecurityDialog.
 */
object GateAuthHelper {

    fun authenticate(
        activity: BaseSimpleActivity,
        title: String,
        requiredHash: String,
        protectionType: Int,
        onResult: (success: Boolean) -> Unit,
    ) {
        if (protectionType == PROTECTION_FINGERPRINT && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                authenticateWithSystemBiometric(activity, title, onResult)
                return
            } catch (_: Throwable) {
                // Fall back to SecurityDialog if device biometric prompt is unavailable
            }
        }
        SecurityDialog(activity, requiredHash, protectionType) { _, _, success ->
            onResult(success)
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun authenticateWithSystemBiometric(
        activity: BaseSimpleActivity,
        title: String,
        onResult: (success: Boolean) -> Unit,
    ) {
        val cancelSignal = CancellationSignal()
        val prompt = BiometricPrompt.Builder(activity)
            .setTitle(title)
            .setNegativeButton(
                activity.getString(org.fossify.commons.R.string.cancel),
                activity.mainExecutor,
            ) { _, _ ->
                onResult(false)
            }
            .build()

        prompt.authenticate(
            cancelSignal,
            activity.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                    onResult(true)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    onResult(false)
                }
            },
        )
    }
}
