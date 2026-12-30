package org.fossify.gallery.vault

import android.view.LayoutInflater
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.isMediaFile
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.gallery.R
import org.fossify.gallery.crypto.EncryptFileDialogHelper
import org.fossify.gallery.crypto.MyFileEncryptCodec
import org.fossify.gallery.databinding.DialogDecryptPasswordBinding
import org.fossify.gallery.databinding.DialogVaultCreateBinding
import java.io.File

object VaultMoveHelper {

    fun movePathsToVault(
        activity: BaseSimpleActivity,
        paths: List<String>,
        onCompleted: (movedCount: Int) -> Unit,
    ) {
        if (paths.isEmpty()) return
        if (!EncryptFileDialogHelper.ensureAllFilesAccessOrPrompt(activity)) return

        ensureBackgroundThread {
            val vaults = VaultEngine.listVaults(activity)
            activity.runOnUiThread {
                if (vaults.isEmpty()) {
                    showCreateVaultDialog(activity) { meta, unlocked ->
                        VaultSession.put(unlocked)
                        executeImport(activity, meta, unlocked, paths, onCompleted)
                    }
                } else {
                    val labels = vaults.map { "${it.name} (${it.itemCount})" }.toMutableList()
                    labels.add(activity.getString(R.string.vault_create_new_option))
                    AlertDialog.Builder(activity)
                        .setTitle(R.string.vault_choose_target_title)
                        .setItems(labels.toTypedArray()) { _, which ->
                            if (which == vaults.size) {
                                showCreateVaultDialog(activity) { meta, unlocked ->
                                    VaultSession.put(unlocked)
                                    executeImport(activity, meta, unlocked, paths, onCompleted)
                                }
                            } else {
                                val target = vaults[which]
                                val existing = VaultSession.get(target.id)
                                if (existing != null) {
                                    executeImport(activity, target, existing, paths, onCompleted)
                                } else {
                                    promptUnlockVault(activity, target) { unlocked ->
                                        VaultSession.put(unlocked)
                                        executeImport(activity, target, unlocked, paths, onCompleted)
                                    }
                                }
                            }
                        }
                        .setNegativeButton(org.fossify.commons.R.string.cancel, null)
                        .show()
                }
            }
        }
    }

    fun moveFoldersToNamedVault(
        activity: BaseSimpleActivity,
        folderPaths: List<String>,
        onCompleted: (movedCount: Int) -> Unit,
    ) {
        if (folderPaths.isEmpty()) return
        if (!EncryptFileDialogHelper.ensureAllFilesAccessOrPrompt(activity)) return

        ensureBackgroundThread {
            val mediaPaths = ArrayList<String>()
            val sourceFolders = ArrayList<File>()
            for (folderPath in folderPaths) {
                val dir = File(folderPath)
                if (!dir.exists() || !dir.isDirectory) continue
                sourceFolders.add(dir)
                dir.listFiles()?.forEach { child ->
                    if (
                        child.isFile &&
                        !child.name.startsWith('.') &&
                        !MyFileEncryptCodec.isEncryptedFileName(child.name) &&
                        child.absolutePath.isMediaFile()
                    ) {
                        mediaPaths.add(child.absolutePath)
                    }
                }
            }

            activity.runOnUiThread {
                if (mediaPaths.isEmpty()) {
                    activity.toast(R.string.vault_folder_empty_media)
                    return@runOnUiThread
                }
                val defaultVaultName = sourceFolders.firstOrNull()?.name.orEmpty()
                showCreateVaultDialog(activity, defaultName = defaultVaultName) { meta, unlocked ->
                    VaultSession.put(unlocked)
                    executeImport(activity, meta, unlocked, mediaPaths) { moved ->
                        if (moved > 0) {
                            ensureBackgroundThread {
                                sourceFolders.forEach { folder ->
                                    val remaining = folder.listFiles()?.filter { it.name != ".nomedia" }.orEmpty()
                                    if (remaining.isEmpty()) {
                                        folder.deleteRecursively()
                                    }
                                }
                            }
                        }
                        onCompleted(moved)
                    }
                }
            }
        }
    }

    fun showCreateVaultDialog(
        activity: BaseSimpleActivity,
        defaultName: String = "",
        onCreated: (VaultMeta, UnlockedVaultKey) -> Unit,
    ) {
        val b = DialogVaultCreateBinding.inflate(LayoutInflater.from(activity))
        if (defaultName.isNotEmpty()) {
            b.vaultCreateName.setText(defaultName)
            b.vaultCreateName.setSelection(defaultName.length)
        }
        EncryptFileDialogHelper.applyPasswordMask(b.vaultCreatePassword, false)
        EncryptFileDialogHelper.applyPasswordMask(b.vaultCreatePasswordConfirm, false)
        b.vaultCreateShowPassword.setOnCheckedChangeListener { _, checked ->
            EncryptFileDialogHelper.applyPasswordMask(b.vaultCreatePassword, checked)
            EncryptFileDialogHelper.applyPasswordMask(b.vaultCreatePasswordConfirm, checked)
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.vault_create_title)
            .setView(b.root)
            .setPositiveButton(org.fossify.commons.R.string.ok, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = b.vaultCreateName.text?.toString()?.trim().orEmpty()
                val pwd = b.vaultCreatePassword.text?.toString().orEmpty()
                val confirm = b.vaultCreatePasswordConfirm.text?.toString().orEmpty()
                if (name.isEmpty()) {
                    activity.toast(R.string.vault_name_empty)
                    return@setOnClickListener
                }
                if (pwd.isEmpty()) {
                    activity.toast(R.string.encrypted_password_empty)
                    return@setOnClickListener
                }
                if (pwd != confirm) {
                    activity.toast(R.string.encrypted_password_mismatch)
                    return@setOnClickListener
                }
                dialog.dismiss()
                activity.toast(R.string.vault_creating)
                ensureBackgroundThread {
                    val chars = pwd.toCharArray()
                    try {
                        val (meta, unlocked) = VaultEngine.createVault(activity, name, chars)
                        activity.runOnUiThread {
                            onCreated(meta, unlocked)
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
                        chars.fill('\u0000')
                    }
                }
            }
        }
        dialog.show()
    }

    fun promptUnlockVault(
        activity: BaseSimpleActivity,
        vault: VaultMeta,
        onUnlocked: (UnlockedVaultKey) -> Unit,
    ) {
        val b = DialogDecryptPasswordBinding.inflate(LayoutInflater.from(activity))
        b.decryptTargetHint.text = activity.getString(R.string.vault_unlock_hint, vault.name)
        b.decryptShredCheckbox.beGone()
        EncryptFileDialogHelper.applyPasswordMask(b.decryptPasswordInput, false)
        b.decryptShowPasswordCheckbox.setOnCheckedChangeListener { _, checked ->
            EncryptFileDialogHelper.applyPasswordMask(b.decryptPasswordInput, checked)
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.vault_unlock_title)
            .setView(b.root)
            .setPositiveButton(R.string.vault_unlock_action, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pwd = b.decryptPasswordInput.text?.toString().orEmpty()
                if (pwd.isEmpty()) {
                    activity.toast(R.string.encrypted_password_empty)
                    return@setOnClickListener
                }
                val btn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                btn.isEnabled = false
                ensureBackgroundThread {
                    val chars = pwd.toCharArray()
                    val unlocked = try {
                        VaultEngine.unlockVault(activity, vault.id, chars)
                    } finally {
                        chars.fill('\u0000')
                    }
                    activity.runOnUiThread {
                        btn.isEnabled = true
                        if (unlocked != null) {
                            dialog.dismiss()
                            onUnlocked(unlocked)
                        } else {
                            activity.toast(R.string.vault_wrong_password)
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun executeImport(
        activity: BaseSimpleActivity,
        vault: VaultMeta,
        unlocked: UnlockedVaultKey,
        paths: List<String>,
        onCompleted: (Int) -> Unit,
    ) {
        activity.toast(activity.getString(R.string.vault_importing_progress, paths.size))
        ensureBackgroundThread {
            var ok = 0
            var fail = 0
            var lastErr = ""
            for (path in paths) {
                try {
                    VaultEngine.importFile(activity, vault.id, unlocked, File(path), shredOriginal = true)
                    ok++
                } catch (t: Throwable) {
                    fail++
                    lastErr = t.message ?: t.javaClass.simpleName
                }
            }
            activity.runOnUiThread {
                val msg = if (fail == 0) {
                    activity.getString(R.string.vault_import_done, ok, vault.name)
                } else {
                    activity.getString(R.string.vault_import_partial, ok, fail, lastErr)
                }
                activity.toast(msg, Toast.LENGTH_LONG)
                onCompleted(ok)
            }
        }
    }
}
