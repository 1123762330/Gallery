package org.fossify.gallery.crypto

import android.text.method.HideReturnsTransformationMethod
import android.text.method.PasswordTransformationMethod
import android.view.LayoutInflater
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.isExternalStorageManager
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isRPlus
import org.fossify.gallery.R
import org.fossify.gallery.databinding.DialogEncryptOptionsBinding
import org.fossify.gallery.extensions.launchGrantAllFilesIntent
import java.io.File

data class EncryptOptionsResult(
    val password: String,
    val secretLevel: Boolean,
    val shredOriginal: Boolean,
)

object EncryptFileDialogHelper {

    fun ensureAllFilesAccessOrPrompt(activity: BaseSimpleActivity): Boolean {
        if (!isRPlus() || isExternalStorageManager()) {
            return true
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.encrypted_all_files_title)
            .setMessage(R.string.encrypted_all_files_dialog_msg)
            .setPositiveButton(R.string.encrypted_grant_now) { _, _ ->
                activity.launchGrantAllFilesIntent()
            }
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .show()
        return false
    }

    fun showEncryptOptionsDialog(
        activity: BaseSimpleActivity,
        title: String,
        targetHint: String,
        onConfirm: (EncryptOptionsResult) -> Unit,
    ) {
        val dialogBinding = DialogEncryptOptionsBinding.inflate(LayoutInflater.from(activity))
        dialogBinding.encryptTargetHint.text = targetHint
        applyPasswordMask(dialogBinding.encryptPasswordInput, false)
        applyPasswordMask(dialogBinding.encryptPasswordConfirm, false)
        dialogBinding.encryptShowPasswordCheckbox.setOnCheckedChangeListener { _, checked ->
            applyPasswordMask(dialogBinding.encryptPasswordInput, checked)
            applyPasswordMask(dialogBinding.encryptPasswordConfirm, checked)
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.encrypted_start_encrypt, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pwd = dialogBinding.encryptPasswordInput.text?.toString().orEmpty()
                val confirm = dialogBinding.encryptPasswordConfirm.text?.toString().orEmpty()
                if (pwd.isEmpty()) {
                    activity.toast(R.string.encrypted_password_empty)
                    return@setOnClickListener
                }
                if (pwd != confirm) {
                    activity.toast(R.string.encrypted_password_mismatch)
                    return@setOnClickListener
                }
                val secretLevel = dialogBinding.encryptModeSec2.isChecked
                val shred = dialogBinding.encryptShredCheckbox.isChecked
                dialog.dismiss()
                onConfirm(EncryptOptionsResult(pwd, secretLevel, shred))
            }
        }
        dialog.show()
    }

    fun applyPasswordMask(editText: EditText, showPlainText: Boolean) {
        val selStart = editText.selectionStart.coerceAtLeast(0)
        val selEnd = editText.selectionEnd.coerceAtLeast(0)
        editText.transformationMethod = if (showPlainText) {
            HideReturnsTransformationMethod.getInstance()
        } else {
            PasswordTransformationMethod.getInstance()
        }
        val len = editText.text?.length ?: 0
        editText.setSelection(selStart.coerceAtMost(len), selEnd.coerceAtMost(len))
    }

    fun encryptSingleFileWithDialog(
        activity: BaseSimpleActivity,
        filePath: String,
        onEncrypted: ((File, Boolean) -> Unit)? = null,
    ) {
        if (!ensureAllFilesAccessOrPrompt(activity)) return
        val sourceFile = File(filePath)
        if (!sourceFile.exists() || !sourceFile.isFile) {
            activity.toast(R.string.encrypted_source_missing)
            return
        }
        val outDir = MyFileEncryptCodec.encryptedFolderFor(sourceFile)
        val hint = activity.getString(R.string.encrypted_single_target_hint, sourceFile.name, outDir.absolutePath)
        showEncryptOptionsDialog(
            activity = activity,
            title = activity.getString(R.string.encrypt_file_action),
            targetHint = hint,
        ) { options ->
            activity.toast(R.string.encrypted_encrypting_single)
            ensureBackgroundThread {
                val pwdChars = options.password.toCharArray()
                try {
                    val outFile = MyFileEncryptCodec.encryptFileToSubfolder(
                        source = sourceFile,
                        password = pwdChars,
                        secretLevel = options.secretLevel,
                    )
                    var shredded = false
                    if (options.shredOriginal) {
                        shredded = FastFileShredder.shredFile(sourceFile, activity.applicationContext)
                    }
                    activity.runOnUiThread {
                        val msg = if (options.shredOriginal && shredded) {
                            activity.getString(R.string.encrypted_single_done_shredded, outFile.name)
                        } else {
                            activity.getString(R.string.encrypted_single_done, outFile.name)
                        }
                        activity.toast(msg, Toast.LENGTH_LONG)
                        onEncrypted?.invoke(outFile, shredded)
                    }
                } catch (t: Throwable) {
                    activity.runOnUiThread {
                        activity.toast(
                            activity.getString(
                                R.string.encrypted_operation_failed,
                                t.message ?: t.javaClass.simpleName
                            ),
                            Toast.LENGTH_LONG
                        )
                    }
                } finally {
                    pwdChars.fill('\u0000')
                }
            }
        }
    }
}
