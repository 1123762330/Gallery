package org.fossify.gallery.activities

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.dialogs.FilePickerDialog
import org.fossify.commons.dialogs.SecurityDialog
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.helpers.PROTECTION_FINGERPRINT
import org.fossify.commons.helpers.SHOW_ALL_TABS
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.interfaces.RefreshRecyclerViewListener
import org.fossify.gallery.R
import org.fossify.gallery.adapters.ManageHiddenFoldersAdapter
import org.fossify.gallery.databinding.ActivityManageFoldersBinding
import org.fossify.gallery.extensions.addNoMedia
import org.fossify.gallery.extensions.config
import org.fossify.gallery.extensions.getNoMediaFolders
import org.fossify.gallery.helpers.DIRECTORY

class HiddenFoldersActivity : SimpleActivity(), RefreshRecyclerViewListener {

    private val binding by viewBinding(ActivityManageFoldersBinding::inflate)
    private var enabledTempShowHiddenHere = false
    private var isUnlocked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        binding.manageFoldersToolbar.menu.clear()
        binding.manageFoldersToolbar.inflateMenu(R.menu.menu_hidden_folders)
        setupOptionsMenu()
        binding.manageFoldersToolbar.title = getString(R.string.private_folders_title)

        setupEdgeToEdge(
            padTopSystem = listOf(binding.manageFoldersAppbar),
            padBottomSystem = listOf(binding.manageFoldersList)
        )
        setupMaterialScrollListener(binding.manageFoldersList, binding.manageFoldersAppbar)

        if (config.isHiddenPasswordProtectionOn) {
            binding.manageFoldersHolder.beGone()
            promptGateUnlock()
        } else {
            isUnlocked = true
            binding.manageFoldersHolder.beVisible()
            updateFolders()
        }
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.manageFoldersAppbar, NavigationIcon.Arrow)
    }

    override fun onDestroy() {
        if (enabledTempShowHiddenHere) {
            config.temporarilyShowHidden = false
            enabledTempShowHiddenHere = false
        }
        super.onDestroy()
    }

    private fun promptGateUnlock() {
        SecurityDialog(
            this,
            config.hiddenPasswordHash,
            config.hiddenProtectionType,
        ) { _, _, success ->
            if (success) {
                isUnlocked = true
                binding.manageFoldersHolder.beVisible()
                updateFolders()
            } else {
                finish()
            }
        }
    }

    private fun changePrivateLock() {
        if (!config.isHiddenPasswordProtectionOn) {
            SecurityDialog(this, "", SHOW_ALL_TABS) { hash, type, success ->
                if (success) {
                    config.isHiddenPasswordProtectionOn = true
                    config.hiddenPasswordHash = hash
                    config.hiddenProtectionType = type
                    val confirmMsg = if (type == PROTECTION_FINGERPRINT) {
                        org.fossify.commons.R.string.fingerprint_setup_successfully
                    } else {
                        org.fossify.commons.R.string.protection_setup_successfully
                    }
                    ConfirmationDialog(this, "", confirmMsg, org.fossify.commons.R.string.ok, 0) {}
                }
            }
            return
        }

        SecurityDialog(
            this,
            config.hiddenPasswordHash,
            config.hiddenProtectionType,
        ) { _, _, verified ->
            if (!verified) return@SecurityDialog
            AlertDialog.Builder(this)
                .setTitle(R.string.encrypted_lock_settings)
                .setItems(
                    arrayOf(
                        getString(R.string.lock_action_change),
                        getString(R.string.lock_action_disable),
                    )
                ) { _, which ->
                    if (which == 0) {
                        SecurityDialog(this, "", SHOW_ALL_TABS) { newHash, newType, setSuccess ->
                            if (setSuccess) {
                                config.isHiddenPasswordProtectionOn = true
                                config.hiddenPasswordHash = newHash
                                config.hiddenProtectionType = newType
                                val confirmMsg = if (newType == PROTECTION_FINGERPRINT) {
                                    org.fossify.commons.R.string.fingerprint_setup_successfully
                                } else {
                                    org.fossify.commons.R.string.protection_setup_successfully
                                }
                                ConfirmationDialog(this, "", confirmMsg, org.fossify.commons.R.string.ok, 0) {}
                            }
                        }
                    } else {
                        config.isHiddenPasswordProtectionOn = false
                        config.hiddenPasswordHash = ""
                        toast(R.string.encrypted_lock_disabled)
                    }
                }
                .setNegativeButton(org.fossify.commons.R.string.cancel, null)
                .show()
        }
    }

    private fun updateFolders() {
        if (!isUnlocked) return
        getNoMediaFolders {
            runOnUiThread {
                binding.manageFoldersPlaceholder.apply {
                    text = getString(R.string.hidden_folders_placeholder)
                    beVisibleIf(it.isEmpty())
                    setTextColor(getProperTextColor())
                }

                val adapter = ManageHiddenFoldersAdapter(this, it, this, binding.manageFoldersList) { clicked ->
                    val folderPath = clicked as? String ?: return@ManageHiddenFoldersAdapter
                    if (!config.temporarilyShowHidden) {
                        config.temporarilyShowHidden = true
                        enabledTempShowHiddenHere = true
                    }
                    Intent(this, MediaActivity::class.java).apply {
                        putExtra(DIRECTORY, folderPath)
                        startActivity(this)
                    }
                }
                binding.manageFoldersList.adapter = adapter
            }
        }
    }

    private fun setupOptionsMenu() {
        binding.manageFoldersToolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.add_folder -> addFolder()
                R.id.private_lock_settings -> changePrivateLock()
                else -> return@setOnMenuItemClickListener false
            }
            return@setOnMenuItemClickListener true
        }
    }

    override fun refreshItems() {
        updateFolders()
    }

    private fun addFolder() {
        if (!isUnlocked) return
        FilePickerDialog(this, config.lastFilepickerPath, false, config.shouldShowHidden, false, true) {
            config.lastFilepickerPath = it
            ensureBackgroundThread {
                addNoMedia(it) {
                    updateFolders()
                }
            }
        }
    }
}
