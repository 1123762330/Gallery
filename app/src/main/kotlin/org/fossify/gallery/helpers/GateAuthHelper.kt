package org.fossify.gallery.helpers

import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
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
 * - On Android 10+ (API 29+) when a device screen lock is configured, enables DEVICE_CREDENTIAL
 *   so the user can fall back to the system PIN/Pattern/Password if fingerprint recognition fails.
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
        val keyguard = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isDeviceSecure = keyguard?.isDeviceSecure == true

        val builder = BiometricPrompt.Builder(activity).setTitle(title)
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && isDeviceSecure -> {
                builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
            }
            Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && isDeviceSecure -> {
                @Suppress("DEPRECATION")
                builder.setDeviceCredentialAllowed(true)
            }
            else -> {
                builder.setNegativeButton(
                    activity.getString(org.fossify.commons.R.string.cancel),
                    activity.mainExecutor,
                ) { _, _ ->
                    onResult(false)
                }
            }
        }

        builder.build().authenticate(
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
