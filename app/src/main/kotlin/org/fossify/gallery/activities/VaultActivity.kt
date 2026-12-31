package org.fossify.gallery.activities

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.format.Formatter
import android.util.LruCache
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.dialogs.FilePickerDialog
import org.fossify.commons.dialogs.SecurityDialog
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.isExternalStorageManager
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.helpers.PROTECTION_FINGERPRINT
import org.fossify.commons.helpers.SHOW_ALL_TABS
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isRPlus
import org.fossify.gallery.BuildConfig
import org.fossify.gallery.R
import org.fossify.gallery.crypto.EncryptFileDialogHelper
import org.fossify.gallery.databinding.ActivityVaultBinding
import org.fossify.gallery.databinding.DialogVaultViewerBinding
import org.fossify.gallery.databinding.ItemVaultCardBinding
import org.fossify.gallery.databinding.ItemVaultMediaBinding
import org.fossify.gallery.extensions.config
import org.fossify.gallery.extensions.launchGrantAllFilesIntent
import org.fossify.gallery.helpers.GateAuthHelper
import org.fossify.gallery.vault.UnlockedVaultKey
import org.fossify.gallery.vault.VaultEngine
import org.fossify.gallery.vault.VaultItem
import org.fossify.gallery.vault.VaultMeta
import org.fossify.gallery.vault.VaultMoveHelper
import org.fossify.gallery.vault.VaultSession
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class VaultActivity : SimpleActivity() {

    private val binding by viewBinding(ActivityVaultBinding::inflate)

    private var isGateUnlocked = false
    private val vaults = ArrayList<VaultMeta>()
    private var activeVault: VaultMeta? = null
    private val items = ArrayList<VaultItem>()
    private val selectedIds = LinkedHashSet<String>()
    private var selectionMode = false
    private val isBusy = AtomicBoolean(false)
    private var suppressAutoLockOnce = false

    private val thumbExecutor = Executors.newFixedThreadPool(3)
    private val thumbCache = object : LruCache<String, Bitmap>(16 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private lateinit var vaultListAdapter: VaultListAdapter
    private lateinit var mediaAdapter: VaultMediaAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(binding.root)
        binding.vaultCoordinator.setBackgroundColor(getProperBackgroundColor())

        setupEdgeToEdge(
            padTopSystem = listOf(binding.vaultAppbar),
            padBottomSystem = listOf(binding.vaultSelectionBar, binding.vaultList, binding.vaultGrid)
        )
        setupMaterialScrollListener(binding.vaultList, binding.vaultAppbar)

        vaultListAdapter = VaultListAdapter()
        binding.vaultList.layoutManager = LinearLayoutManager(this)
        binding.vaultList.adapter = vaultListAdapter

        mediaAdapter = VaultMediaAdapter()
        binding.vaultGrid.layoutManager = GridLayoutManager(this, 3)
        binding.vaultGrid.adapter = mediaAdapter

        setupControls()
        setupToolbarMenu()

        if (config.isVaultGatePasswordProtectionOn) {
            binding.vaultContent.beGone()
            promptMainGateUnlock()
        } else {
            isGateUnlocked = true
            binding.vaultContent.beVisible()
            reloadVaultList()
        }
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.vaultAppbar, NavigationIcon.Arrow)
        binding.vaultToolbar.setNavigationOnClickListener {
            if (!onBackPressedCompat()) {
                finish()
            }
        }
        suppressAutoLockOnce = false
        updatePermissionBanner()
        refreshToolbarState()
    }

    override fun onStop() {
        super.onStop()
        if (!suppressAutoLockOnce && !isChangingConfigurations) {
            lockAllAndReturnToList()
            if (config.isVaultGatePasswordProtectionOn) {
                isGateUnlocked = false
                binding.vaultContent.beGone()
            }
        }
    }

    override fun onRestart() {
        super.onRestart()
        if (!isGateUnlocked && config.isVaultGatePasswordProtectionOn) {
            binding.vaultContent.beGone()
            promptMainGateUnlock()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        thumbCache.evictAll()
        thumbExecutor.shutdownNow()
        ensureBackgroundThread {
            VaultEngine.shredTempPreviewDir(applicationContext)
        }
    }

    override fun onBackPressedCompat(): Boolean {
        if (selectionMode) {
            exitSelectionMode()
            return true
        }
        if (activeVault != null) {
            returnToVaultList()
            return true
        }
        return false
    }

    private fun promptMainGateUnlock() {
        GateAuthHelper.authenticate(
            activity = this,
            title = getString(R.string.vault_title),
            requiredHash = config.vaultGatePasswordHash,
            protectionType = config.vaultGateProtectionType,
        ) { success ->
            if (success) {
                isGateUnlocked = true
                binding.vaultContent.beVisible()
                reloadVaultList()
            } else {
                finish()
            }
        }
    }

    private fun manageMainGateLock() {
        if (!config.isVaultGatePasswordProtectionOn) {
            SecurityDialog(this, "", SHOW_ALL_TABS) { hash, type, success ->
                if (success) {
                    config.isVaultGatePasswordProtectionOn = true
                    config.vaultGatePasswordHash = hash
                    config.vaultGateProtectionType = type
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

        GateAuthHelper.authenticate(
            activity = this,
            title = getString(R.string.vault_title),
            requiredHash = config.vaultGatePasswordHash,
            protectionType = config.vaultGateProtectionType,
        ) { verified ->
            if (!verified) return@authenticate
            AlertDialog.Builder(this)
                .setTitle(R.string.vault_gate_lock_settings)
                .setItems(
                    arrayOf(
                        getString(R.string.lock_action_change),
                        getString(R.string.lock_action_disable),
                    )
                ) { _, which ->
                    if (which == 0) {
                        SecurityDialog(this, "", SHOW_ALL_TABS) { newHash, newType, setSuccess ->
                            if (setSuccess) {
                                config.isVaultGatePasswordProtectionOn = true
                                config.vaultGatePasswordHash = newHash
                                config.vaultGateProtectionType = newType
                                val confirmMsg = if (newType == PROTECTION_FINGERPRINT) {
                                    org.fossify.commons.R.string.fingerprint_setup_successfully
                                } else {
                                    org.fossify.commons.R.string.protection_setup_successfully
                                }
                                ConfirmationDialog(this, "", confirmMsg, org.fossify.commons.R.string.ok, 0) {}
                            }
                        }
                    } else {
                        config.isVaultGatePasswordProtectionOn = false
                        config.vaultGatePasswordHash = ""
                        toast(R.string.encrypted_lock_disabled)
                    }
                }
                .setNegativeButton(org.fossify.commons.R.string.cancel, null)
                .show()
        }
    }

    private fun setupControls() {
        val textColor = getProperTextColor()
        binding.vaultPermissionText.setTextColor(textColor)
        binding.vaultProgressLabel.setTextColor(textColor)
        binding.vaultEmptyText.setTextColor(textColor)
        binding.vaultSelectedCount.setTextColor(textColor)

        binding.vaultPermissionGrantBtn.setOnClickListener {
            suppressAutoLockOnce = true
            launchGrantAllFilesIntent()
        }
        binding.vaultSelectAllBtn.setOnClickListener {
            if (selectedIds.size == items.size) {
                selectedIds.clear()
            } else {
                selectedIds.clear()
                items.forEach { selectedIds.add(it.id) }
            }
            mediaAdapter.notifyDataSetChanged()
            updateSelectionBar()
        }
        binding.vaultRestoreSelectedBtn.setOnClickListener { restoreSelectedItems() }
        binding.vaultDeleteSelectedBtn.setOnClickListener { confirmDeleteSelectedItems() }
    }

    private fun setupToolbarMenu() {
        binding.vaultToolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_vault_create -> {
                    openCreateVaultDialog()
                    true
                }
                R.id.menu_vault_gate_lock -> {
                    manageMainGateLock()
                    true
                }
                R.id.menu_vault_lock_now -> {
                    lockAllAndReturnToList()
                    toast(R.string.vault_locked_toast)
                    true
                }
                R.id.menu_vault_storage_dir -> {
                    showStorageDirDialog()
                    true
                }
                R.id.menu_vault_rename -> {
                    activeVault?.let { renameVault(it) }
                    true
                }
                R.id.menu_vault_restore_all -> {
                    activeVault?.let { restoreAllInVault(it) }
                    true
                }
                R.id.menu_vault_delete -> {
                    activeVault?.let { confirmDeleteVault(it) }
                    true
                }
                else -> false
            }
        }
    }

    private fun refreshToolbarState() {
        val current = activeVault
        val inVault = current != null
        binding.vaultToolbar.title = if (inVault) {
            getString(R.string.vault_header_unlocked, current!!.name, items.size)
        } else {
            getString(R.string.vault_title)
        }
        binding.vaultToolbar.menu.apply {
            findItem(R.id.menu_vault_create)?.isVisible = !inVault
            findItem(R.id.menu_vault_gate_lock)?.isVisible = !inVault
            findItem(R.id.menu_vault_storage_dir)?.isVisible = !inVault
            findItem(R.id.menu_vault_rename)?.isVisible = inVault
            findItem(R.id.menu_vault_restore_all)?.isVisible = inVault
            findItem(R.id.menu_vault_delete)?.isVisible = inVault
        }
    }

    private fun updatePermissionBanner() {
        binding.vaultPermissionBanner.beVisibleIf(isRPlus() && !isExternalStorageManager())
    }

    private fun returnToVaultList() {
        activeVault = null
        thumbCache.evictAll()
        items.clear()
        exitSelectionMode()
        mediaAdapter.notifyDataSetChanged()
        reloadVaultList()
    }

    private fun lockAllAndReturnToList() {
        VaultSession.lockAll()
        activeVault = null
        thumbCache.evictAll()
        items.clear()
        exitSelectionMode()
        mediaAdapter.notifyDataSetChanged()
        ensureBackgroundThread {
            VaultEngine.shredTempPreviewDir(applicationContext)
        }
        renderCurrentState()
    }

    private fun reloadVaultList() {
        if (!isGateUnlocked) return
        ensureBackgroundThread {
            val found = VaultEngine.listVaults(this)
            runOnUiThread {
                vaults.clear()
                vaults.addAll(found)
                vaultListAdapter.notifyDataSetChanged()
                renderCurrentState()
            }
        }
    }

    private fun renderCurrentState() {
        refreshToolbarState()
        val current = activeVault
        if (current == null) {
            binding.vaultGrid.beGone()
            if (vaults.isEmpty()) {
                binding.vaultList.beGone()
                binding.vaultEmptyState.beVisible()
                binding.vaultEmptyText.text = getString(R.string.vault_empty_no_vaults)
                binding.vaultEmptyActionBtn.beVisible()
                binding.vaultEmptyActionBtn.text = getString(R.string.vault_create_title)
                binding.vaultEmptyActionBtn.setOnClickListener { openCreateVaultDialog() }
            } else {
                binding.vaultEmptyState.beGone()
                binding.vaultList.beVisible()
                vaultListAdapter.notifyDataSetChanged()
            }
            return
        }

        binding.vaultList.beGone()
        if (items.isEmpty()) {
            binding.vaultGrid.beGone()
            binding.vaultEmptyState.beVisible()
            binding.vaultEmptyText.text = getString(R.string.vault_empty_items_hint)
            binding.vaultEmptyActionBtn.beGone()
        } else {
            binding.vaultEmptyState.beGone()
            binding.vaultGrid.beVisible()
        }
    }

    private fun openVault(vault: VaultMeta) {
        val existing = VaultSession.get(vault.id)
        if (existing != null) {
            activeVault = vault
            loadItemsForVault(vault, existing)
        } else {
            VaultMoveHelper.promptUnlockVault(this, vault) { unlocked ->
                VaultSession.put(unlocked)
                activeVault = vault
                loadItemsForVault(vault, unlocked)
            }
        }
    }

    private fun openCreateVaultDialog() {
        if (!EncryptFileDialogHelper.ensureAllFilesAccessOrPrompt(this)) return
        VaultMoveHelper.showCreateVaultDialog(this) { meta, unlocked ->
            VaultSession.put(unlocked)
            vaults.add(meta)
            vaultListAdapter.notifyDataSetChanged()
            renderCurrentState()
            toast(getString(R.string.vault_created_toast, meta.name))
        }
    }

    private fun loadItemsForVault(vault: VaultMeta, unlocked: UnlockedVaultKey) {
        setBusy(true, getString(R.string.vault_loading_items), 0, 0)
        ensureBackgroundThread {
            val loaded = VaultEngine.listItems(this, vault.id, unlocked.secretKey)
            runOnUiThread {
                setBusy(false, "", 0, 0)
                items.clear()
                items.addAll(loaded)
                val idx = vaults.indexOfFirst { it.id == vault.id }
                if (idx >= 0) {
                    vaults[idx] = vaults[idx].copy(itemCount = loaded.size)
                    activeVault = vaults[idx]
                }
                exitSelectionMode()
                mediaAdapter.notifyDataSetChanged()
                renderCurrentState()
            }
        }
    }

    private fun showVaultCardMenu(vault: VaultMeta) {
        val actions = arrayOf(
            getString(R.string.vault_rename),
            getString(R.string.vault_restore_all),
            getString(R.string.vault_delete_vault),
        )
        AlertDialog.Builder(this)
            .setTitle(vault.name)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> renameVault(vault)
                    1 -> restoreAllInVault(vault)
                    2 -> confirmDeleteVault(vault)
                }
            }
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .show()
    }

    private fun renameVault(vault: VaultMeta) {
        val input = EditText(this).apply {
            setText(vault.name)
            setSelection(vault.name.length)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.vault_rename)
            .setView(input)
            .setPositiveButton(org.fossify.commons.R.string.ok) { _, _ ->
                val newName = input.text?.toString()?.trim().orEmpty()
                if (newName.isEmpty()) {
                    toast(R.string.vault_name_empty)
                    return@setPositiveButton
                }
                ensureBackgroundThread {
                    VaultEngine.renameVault(this, vault.id, newName)
                    runOnUiThread {
                        val updated = vault.copy(name = newName)
                        val idx = vaults.indexOfFirst { it.id == vault.id }
                        if (idx >= 0) vaults[idx] = updated
                        if (activeVault?.id == vault.id) activeVault = updated
                        vaultListAdapter.notifyDataSetChanged()
                        renderCurrentState()
                    }
                }
            }
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .show()
    }

    private fun restoreAllInVault(vault: VaultMeta) {
        val existing = VaultSession.get(vault.id)
        val proceed: (UnlockedVaultKey) -> Unit = { key ->
            ensureBackgroundThread {
                val allItems = VaultEngine.listItems(this, vault.id, key.secretKey)
                runOnUiThread {
                    if (allItems.isEmpty()) {
                        toast(R.string.vault_empty_items_hint)
                    } else {
                        AlertDialog.Builder(this)
                            .setTitle(R.string.vault_restore_all)
                            .setMessage(getString(R.string.vault_restore_all_confirm, allItems.size))
                            .setPositiveButton(org.fossify.commons.R.string.yes) { _, _ ->
                                restoreItemList(allItems, vault, key)
                            }
                            .setNegativeButton(org.fossify.commons.R.string.no, null)
                            .show()
                    }
                }
            }
        }
        if (existing != null) {
            proceed(existing)
        } else {
            VaultMoveHelper.promptUnlockVault(this, vault) { unlocked ->
                VaultSession.put(unlocked)
                proceed(unlocked)
            }
        }
    }

    private fun showStorageDirDialog() {
        val currentDir = VaultEngine.vaultsRootDir(this).absolutePath
        val defaultDir = VaultEngine.defaultVaultsRootDir(this).absolutePath
        AlertDialog.Builder(this)
            .setTitle(R.string.vault_storage_dir_title)
            .setMessage(getString(R.string.vault_storage_dir_msg, currentDir))
            .setPositiveButton(R.string.vault_storage_dir_change) { _, _ ->
                if (!EncryptFileDialogHelper.ensureAllFilesAccessOrPrompt(this)) return@setPositiveButton
                val startPath = config.vaultStorageDir.ifEmpty { config.lastFilepickerPath }
                FilePickerDialog(this, startPath, false, true, false, true) { pickedPath ->
                    config.lastFilepickerPath = pickedPath
                    applyStorageDirChange(pickedPath)
                }
            }
            .setNeutralButton(R.string.vault_storage_dir_reset) { _, _ ->
                if (currentDir.equals(defaultDir, ignoreCase = true)) {
                    toast(R.string.vault_storage_dir_already_default)
                } else {
                    applyStorageDirChange("")
                }
            }
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .show()
    }

    private fun applyStorageDirChange(newPath: String) {
        if (isBusy.get()) return
        setBusy(true, getString(R.string.vault_storage_dir_migrating), 0, 0)
        ensureBackgroundThread {
            try {
                val moved = VaultEngine.changeStorageDirAndMigrate(this, newPath)
                runOnUiThread {
                    setBusy(false, "", 0, 0)
                    activeVault = null
                    thumbCache.evictAll()
                    items.clear()
                    exitSelectionMode()
                    mediaAdapter.notifyDataSetChanged()
                    val finalPath = VaultEngine.vaultsRootDir(this).absolutePath
                    toast(getString(R.string.vault_storage_dir_done, moved, finalPath), Toast.LENGTH_LONG)
                    reloadVaultList()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    setBusy(false, "", 0, 0)
                    toast(
                        getString(R.string.encrypted_operation_failed, t.message ?: t.javaClass.simpleName),
                        Toast.LENGTH_LONG
                    )
                }
            }
        }
    }

    private fun confirmDeleteVault(vault: VaultMeta) {
        val options = arrayOf(
            getString(R.string.vault_delete_restore_first),
            getString(R.string.vault_delete_destroy_all),
        )
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.vault_delete_confirm_title, vault.name))
            .setItems(options) { _, which ->
                if (which == 0) {
                    val unlocked = VaultSession.get(vault.id)
                    if (unlocked == null) {
                        VaultMoveHelper.promptUnlockVault(this, vault) { key ->
                            executeDeleteVault(vault, restoreFirst = true, key = key)
                        }
                    } else {
                        executeDeleteVault(vault, restoreFirst = true, key = unlocked)
                    }
                } else {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.vault_delete_destroy_all)
                        .setMessage(getString(R.string.vault_delete_destroy_warning, vault.name))
                        .setPositiveButton(org.fossify.commons.R.string.delete) { _, _ ->
                            executeDeleteVault(vault, restoreFirst = false, key = null)
                        }
                        .setNegativeButton(org.fossify.commons.R.string.cancel, null)
                        .show()
                }
            }
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .show()
    }

    private fun executeDeleteVault(vault: VaultMeta, restoreFirst: Boolean, key: UnlockedVaultKey?) {
        setBusy(true, getString(R.string.vault_processing), 0, 0)
        ensureBackgroundThread {
            try {
                VaultEngine.deleteVault(this, vault.id, restoreFirst, key?.secretKey)
                runOnUiThread {
                    setBusy(false, "", 0, 0)
                    if (activeVault?.id == vault.id) {
                        activeVault = null
                        items.clear()
                    }
                    thumbCache.evictAll()
                    toast(R.string.vault_deleted_toast)
                    reloadVaultList()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    setBusy(false, "", 0, 0)
                    toast(
                        getString(R.string.encrypted_operation_failed, t.message ?: t.javaClass.simpleName),
                        Toast.LENGTH_LONG
                    )
                }
            }
        }
    }

    private fun openItem(position: Int) {
        val current = activeVault ?: return
        val unlocked = VaultSession.get(current.id) ?: return
        val item = items.getOrNull(position) ?: return
        if (item.isVideo) {
            playEncryptedVideo(current, item, unlocked)
        } else {
            openImageViewerDialog(current, unlocked, position)
        }
    }

    private fun playEncryptedVideo(vault: VaultMeta, item: VaultItem, unlocked: UnlockedVaultKey) {
        if (isBusy.get()) return
        setBusy(true, getString(R.string.encrypted_decrypting_preview), 0, 0)
        ensureBackgroundThread {
            try {
                val tempFile = VaultEngine.decryptVideoToTempFile(this, vault.id, item, unlocked.secretKey)
                val uri = FileProvider.getUriForFile(this, "${BuildConfig.APPLICATION_ID}.provider", tempFile)
                runOnUiThread {
                    setBusy(false, "", 0, 0)
                    suppressAutoLockOnce = true
                    val playIntent = Intent(this, VideoPlayerActivity::class.java).apply {
                        setDataAndType(uri, item.mimeType.ifBlank { "video/*" })
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    try {
                        startActivity(playIntent)
                    } catch (_: Throwable) {
                        val fallback = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "video/*")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(fallback)
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    setBusy(false, "", 0, 0)
                    toast(
                        getString(R.string.encrypted_operation_failed, t.message ?: t.javaClass.simpleName),
                        Toast.LENGTH_LONG
                    )
                }
            }
        }
    }

    private fun openImageViewerDialog(vault: VaultMeta, unlocked: UnlockedVaultKey, startIndex: Int) {
        val imageItems = items.filter { !it.isVideo }.toMutableList()
        if (imageItems.isEmpty()) return
        val clickedItem = items.getOrNull(startIndex)
        var currentIndex = imageItems.indexOfFirst { it.id == clickedItem?.id }.coerceAtLeast(0)

        val dlgBinding = DialogVaultViewerBinding.inflate(LayoutInflater.from(this))
        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setContentView(dlgBinding.root)

        var currentBitmap: Bitmap? = null

        fun loadAt(idx: Int) {
            if (imageItems.isEmpty()) {
                dialog.dismiss()
                return
            }
            currentIndex = idx.coerceIn(0, imageItems.lastIndex)
            val target = imageItems[currentIndex]
            val sizeStr = Formatter.formatShortFileSize(this, target.size)
            dlgBinding.vaultViewerTitle.text = "(${currentIndex + 1}/${imageItems.size}) ${target.originalName} · $sizeStr"
            dlgBinding.vaultViewerPrev.isEnabled = currentIndex > 0
            dlgBinding.vaultViewerNext.isEnabled = currentIndex < imageItems.lastIndex

            ensureBackgroundThread {
                val bmp = runCatching {
                    VaultEngine.decryptImageToBitmap(this, vault.id, target.id, unlocked.secretKey, maxSide = 2400)
                }.getOrNull()
                runOnUiThread {
                    if (!dialog.isShowing) {
                        bmp?.recycle()
                        return@runOnUiThread
                    }
                    dlgBinding.vaultViewerImage.setImageBitmap(bmp)
                    currentBitmap?.let { if (it !== bmp && !it.isRecycled) it.recycle() }
                    currentBitmap = bmp
                    if (bmp == null) {
                        toast(R.string.encrypted_preview_decode_failed)
                    }
                }
            }
        }

        dlgBinding.vaultViewerClose.setOnClickListener { dialog.dismiss() }
        dlgBinding.vaultViewerPrev.setOnClickListener { if (currentIndex > 0) loadAt(currentIndex - 1) }
        dlgBinding.vaultViewerNext.setOnClickListener { if (currentIndex < imageItems.lastIndex) loadAt(currentIndex + 1) }

        dlgBinding.vaultViewerRestore.setOnClickListener {
            val target = imageItems.getOrNull(currentIndex) ?: return@setOnClickListener
            ensureBackgroundThread {
                try {
                    val out = VaultEngine.restoreItemToOriginal(this, vault.id, target, unlocked.secretKey)
                    val vaultRemoved = VaultEngine.cleanupVaultIfEmpty(this, vault.id)
                    runOnUiThread {
                        if (vaultRemoved) {
                            dialog.dismiss()
                            toast(getString(R.string.vault_restore_and_cleaned_done, 1), Toast.LENGTH_LONG)
                            returnToVaultList()
                        } else {
                            toast(getString(R.string.vault_restore_single_done, out.name))
                            items.removeAll { it.id == target.id }
                            imageItems.removeAt(currentIndex)
                            thumbCache.remove(target.id)
                            mediaAdapter.notifyDataSetChanged()
                            renderCurrentState()
                            loadAt(currentIndex)
                        }
                    }
                } catch (t: Throwable) {
                    runOnUiThread {
                        toast(
                            getString(R.string.encrypted_operation_failed, t.message ?: t.javaClass.simpleName),
                            Toast.LENGTH_LONG
                        )
                    }
                }
            }
        }

        dlgBinding.vaultViewerDelete.setOnClickListener {
            val target = imageItems.getOrNull(currentIndex) ?: return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle(org.fossify.commons.R.string.delete)
                .setMessage(getString(R.string.vault_delete_item_confirm, target.originalName))
                .setPositiveButton(org.fossify.commons.R.string.delete) { _, _ ->
                    ensureBackgroundThread {
                        VaultEngine.deleteItemPermanently(this, vault.id, target.id)
                        runOnUiThread {
                            items.removeAll { it.id == target.id }
                            imageItems.removeAt(currentIndex)
                            thumbCache.remove(target.id)
                            mediaAdapter.notifyDataSetChanged()
                            renderCurrentState()
                            loadAt(currentIndex)
                        }
                    }
                }
                .setNegativeButton(org.fossify.commons.R.string.cancel, null)
                .show()
        }

        dialog.setOnDismissListener {
            dlgBinding.vaultViewerImage.setImageDrawable(null)
            currentBitmap?.let { if (!it.isRecycled) it.recycle() }
            currentBitmap = null
        }

        dialog.show()
        loadAt(currentIndex)
    }

    private fun restoreSelectedItems() {
        val current = activeVault ?: return
        val unlocked = VaultSession.get(current.id) ?: return
        val targets = items.filter { selectedIds.contains(it.id) }
        if (targets.isEmpty()) return
        restoreItemList(targets, current, unlocked)
    }

    private fun restoreItemList(targets: List<VaultItem>, vault: VaultMeta, unlocked: UnlockedVaultKey) {
        if (isBusy.get()) return
        setBusy(true, getString(R.string.encrypted_batch_progress, 0, targets.size), 0, targets.size)
        ensureBackgroundThread {
            var ok = 0
            var fail = 0
            var lastErr = ""
            val restoredIds = HashSet<String>()
            targets.forEachIndexed { idx, item ->
                try {
                    VaultEngine.restoreItemToOriginal(this, vault.id, item, unlocked.secretKey)
                    restoredIds.add(item.id)
                    ok++
                } catch (t: Throwable) {
                    fail++
                    lastErr = t.message ?: t.javaClass.simpleName
                }
                runOnUiThread {
                    setBusy(true, getString(R.string.encrypted_batch_progress, idx + 1, targets.size), idx + 1, targets.size)
                }
            }
            val vaultRemoved = if (ok > 0) VaultEngine.cleanupVaultIfEmpty(this, vault.id) else false
            runOnUiThread {
                setBusy(false, "", 0, 0)
                if (vaultRemoved) {
                    if (activeVault?.id == vault.id) {
                        returnToVaultList()
                    } else {
                        reloadVaultList()
                    }
                } else if (activeVault?.id == vault.id) {
                    items.removeAll { restoredIds.contains(it.id) }
                    restoredIds.forEach { thumbCache.remove(it) }
                    exitSelectionMode()
                    mediaAdapter.notifyDataSetChanged()
                    renderCurrentState()
                } else {
                    reloadVaultList()
                }
                val msg = when {
                    fail > 0 -> getString(R.string.vault_restore_batch_partial, ok, fail, lastErr)
                    vaultRemoved -> getString(R.string.vault_restore_and_cleaned_done, ok)
                    else -> getString(R.string.vault_restore_batch_done, ok)
                }
                toast(msg, Toast.LENGTH_LONG)
            }
        }
    }

    private fun confirmDeleteSelectedItems() {
        val current = activeVault ?: return
        val targets = items.filter { selectedIds.contains(it.id) }
        if (targets.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(org.fossify.commons.R.string.delete)
            .setMessage(getString(R.string.vault_delete_selected_confirm, targets.size))
            .setPositiveButton(org.fossify.commons.R.string.delete) { _, _ ->
                setBusy(true, getString(R.string.vault_processing), 0, 0)
                ensureBackgroundThread {
                    targets.forEach { VaultEngine.deleteItemPermanently(this, current.id, it.id) }
                    val removedIds = targets.map { it.id }.toHashSet()
                    runOnUiThread {
                        setBusy(false, "", 0, 0)
                        items.removeAll { removedIds.contains(it.id) }
                        removedIds.forEach { thumbCache.remove(it) }
                        exitSelectionMode()
                        mediaAdapter.notifyDataSetChanged()
                        renderCurrentState()
                        toast(getString(R.string.similar_deleted_done, targets.size))
                    }
                }
            }
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .show()
    }

    private fun exitSelectionMode() {
        selectionMode = false
        selectedIds.clear()
        updateSelectionBar()
    }

    private fun updateSelectionBar() {
        binding.vaultSelectionBar.beVisibleIf(selectionMode && selectedIds.isNotEmpty())
        binding.vaultSelectedCount.text = getString(R.string.vault_selected_count, selectedIds.size)
    }

    private fun setBusy(busy: Boolean, label: String, current: Int, total: Int) {
        isBusy.set(busy)
        binding.vaultProgressHolder.beVisibleIf(busy)
        binding.vaultProgressLabel.text = label
        if (total > 0) {
            binding.vaultProgressBar.isIndeterminate = false
            binding.vaultProgressBar.max = total
            binding.vaultProgressBar.progress = current
        } else {
            binding.vaultProgressBar.isIndeterminate = true
        }
    }

    private inner class VaultListAdapter : RecyclerView.Adapter<VaultListAdapter.Holder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val b = ItemVaultCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(b)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(vaults[position])
        }

        override fun getItemCount(): Int = vaults.size

        inner class Holder(private val b: ItemVaultCardBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(vault: VaultMeta) {
                val textColor = getProperTextColor()
                val primaryColor = getProperPrimaryColor()
                val unlocked = VaultSession.isUnlocked(vault.id)

                b.vaultCardBadge.text = if (unlocked) "🔓" else "🔒"
                b.vaultCardName.setTextColor(textColor)
                b.vaultCardName.text = vault.name
                b.vaultCardSubtitle.setTextColor(if (unlocked) primaryColor else textColor)
                val stateLabel = getString(if (unlocked) R.string.vault_state_unlocked else R.string.vault_state_locked)
                b.vaultCardSubtitle.text = getString(R.string.vault_card_subtitle_format, vault.itemCount, stateLabel)
                b.vaultCardMoreBtn.setTextColor(textColor)

                b.root.setOnClickListener { openVault(vault) }
                b.vaultCardMoreBtn.setOnClickListener { showVaultCardMenu(vault) }
                b.root.setOnLongClickListener {
                    showVaultCardMenu(vault)
                    true
                }
            }
        }
    }

    private inner class VaultMediaAdapter : RecyclerView.Adapter<VaultMediaAdapter.Holder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val b = ItemVaultMediaBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(b)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(items[position], position)
        }

        override fun getItemCount(): Int = items.size

        inner class Holder(private val b: ItemVaultMediaBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: VaultItem, position: Int) {
                b.vaultItemVideoBadge.beVisibleIf(item.isVideo)
                val isSelected = selectedIds.contains(item.id)
                b.vaultItemSelectedScrim.beVisibleIf(isSelected)
                b.vaultItemCheckbox.beVisibleIf(selectionMode)
                b.vaultItemCheckbox.setOnCheckedChangeListener(null)
                b.vaultItemCheckbox.isChecked = isSelected

                b.vaultItemThumb.tag = item.id
                val cached = thumbCache.get(item.id)
                if (cached != null && !cached.isRecycled) {
                    b.vaultItemThumb.setImageBitmap(cached)
                } else {
                    b.vaultItemThumb.setImageDrawable(null)
                    val vaultId = activeVault?.id
                    val unlocked = vaultId?.let { VaultSession.get(it) }
                    if (vaultId != null && unlocked != null) {
                        thumbExecutor.execute {
                            val bytes = VaultEngine.decryptThumbnailBytes(this@VaultActivity, vaultId, item.id, unlocked.secretKey)
                            val bmp = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                            if (bmp != null) {
                                thumbCache.put(item.id, bmp)
                                runOnUiThread {
                                    if (b.vaultItemThumb.tag == item.id && !isDestroyed) {
                                        b.vaultItemThumb.setImageBitmap(bmp)
                                    }
                                }
                            }
                        }
                    }
                }

                b.vaultItemCheckbox.setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedIds.add(item.id) else selectedIds.remove(item.id)
                    if (selectedIds.isEmpty()) {
                        selectionMode = false
                        notifyDataSetChanged()
                    } else {
                        b.vaultItemSelectedScrim.beVisibleIf(checked)
                    }
                    updateSelectionBar()
                }

                b.root.setOnClickListener {
                    if (selectionMode) {
                        val next = !selectedIds.contains(item.id)
                        if (next) selectedIds.add(item.id) else selectedIds.remove(item.id)
                        if (selectedIds.isEmpty()) {
                            selectionMode = false
                            notifyDataSetChanged()
                        } else {
                            notifyItemChanged(bindingAdapterPosition)
                        }
                        updateSelectionBar()
                    } else {
                        openItem(bindingAdapterPosition)
                    }
                }

                b.root.setOnLongClickListener {
                    selectionMode = true
                    selectedIds.add(item.id)
                    notifyDataSetChanged()
                    updateSelectionBar()
                    true
                }
            }
        }
    }
}
