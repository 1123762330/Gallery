package org.fossify.gallery.activities

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.dialogs.SecurityDialog
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.internalStoragePath
import org.fossify.commons.extensions.isExternalStorageManager
import org.fossify.commons.extensions.sdCardPath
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
import org.fossify.gallery.crypto.FastFileShredder
import org.fossify.gallery.crypto.MyFileEncryptCodec
import org.fossify.gallery.databinding.ActivityEncryptedFilesBinding
import org.fossify.gallery.databinding.DialogDecryptPasswordBinding
import org.fossify.gallery.databinding.DialogEncryptedImagePreviewBinding
import org.fossify.gallery.databinding.ItemEncryptedEntryBinding
import org.fossify.gallery.extensions.config
import org.fossify.gallery.extensions.getCachedDirectories
import org.fossify.gallery.extensions.launchGrantAllFilesIntent
import org.fossify.gallery.helpers.GateAuthHelper
import org.fossify.gallery.models.Directory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class EncryptedFilesActivity : SimpleActivity() {

    private val binding by viewBinding(ActivityEncryptedFilesBinding::inflate)

    private var isUnlocked = false
    private var selectedTab = TAB_BROWSE
    private var isBusy = AtomicBoolean(false)

    private val allEncryptedFiles = ArrayList<File>()
    private val mediaDirectories = ArrayList<Directory>()
    private var currentTreePath: String = ""
    private val tempPreviewFiles = ArrayList<File>()

    private lateinit var listAdapter: EntryAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        binding.encryptedCoordinator.setBackgroundColor(getProperBackgroundColor())

        setupEdgeToEdge(
            padTopSystem = listOf(binding.encryptedAppbar),
            padBottomSystem = listOf(binding.encryptedList)
        )
        setupMaterialScrollListener(binding.encryptedList, binding.encryptedAppbar)

        listAdapter = EntryAdapter()
        binding.encryptedList.layoutManager = LinearLayoutManager(this)
        binding.encryptedList.adapter = listAdapter

        setupToolbarMenu()
        setupControls()

        if (config.isEncryptedFilesPasswordProtectionOn) {
            binding.encryptedContentHolder.beGone()
            promptGateUnlock()
        } else {
            isUnlocked = true
            binding.encryptedContentHolder.beVisible()
            refreshAllData()
        }
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.encryptedAppbar, NavigationIcon.Arrow)
        updatePermissionBanner()
        if (isUnlocked && allEncryptedFiles.isEmpty() && !isBusy.get()) {
            refreshAllData()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        shredTempPreviewFiles()
    }

    override fun onBackPressedCompat(): Boolean {
        if (selectedTab == TAB_BROWSE && currentTreePath.isNotEmpty()) {
            navigateUpTree()
            return true
        }
        return false
    }

    private fun promptGateUnlock() {
        GateAuthHelper.authenticate(
            activity = this,
            title = getString(R.string.encrypted_files_title),
            requiredHash = config.encryptedFilesPasswordHash,
            protectionType = config.encryptedFilesProtectionType,
        ) { success ->
            if (success) {
                isUnlocked = true
                binding.encryptedContentHolder.beVisible()
                refreshAllData()
            } else {
                finish()
            }
        }
    }

    private fun setupToolbarMenu() {
        binding.encryptedToolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_encrypted_refresh -> {
                    if (!isBusy.get()) refreshAllData()
                    true
                }
                R.id.menu_encrypted_lock_settings -> {
                    manageIndependentGateLock()
                    true
                }
                else -> false
            }
        }
    }

    private fun manageIndependentGateLock() {
        if (!config.isEncryptedFilesPasswordProtectionOn) {
            SecurityDialog(this, "", SHOW_ALL_TABS) { hash, type, success ->
                if (success) {
                    config.isEncryptedFilesPasswordProtectionOn = true
                    config.encryptedFilesPasswordHash = hash
                    config.encryptedFilesProtectionType = type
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
            title = getString(R.string.encrypted_files_title),
            requiredHash = config.encryptedFilesPasswordHash,
            protectionType = config.encryptedFilesProtectionType,
        ) { verified ->
            if (!verified) return@authenticate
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
                                config.isEncryptedFilesPasswordProtectionOn = true
                                config.encryptedFilesPasswordHash = newHash
                                config.encryptedFilesProtectionType = newType
                                val confirmMsg = if (newType == PROTECTION_FINGERPRINT) {
                                    org.fossify.commons.R.string.fingerprint_setup_successfully
                                } else {
                                    org.fossify.commons.R.string.protection_setup_successfully
                                }
                                ConfirmationDialog(this, "", confirmMsg, org.fossify.commons.R.string.ok, 0) {}
                            }
                        }
                    } else {
                        config.isEncryptedFilesPasswordProtectionOn = false
                        config.encryptedFilesPasswordHash = ""
                        toast(R.string.encrypted_lock_disabled)
                    }
                }
                .setNegativeButton(org.fossify.commons.R.string.cancel, null)
                .show()
        }
    }

    private fun setupControls() {
        binding.encryptedPermissionGrantBtn.setOnClickListener {
            launchGrantAllFilesIntent()
        }
        binding.encryptedTabBrowse.setOnClickListener {
            selectedTab = TAB_BROWSE
            renderCurrentTab()
        }
        binding.encryptedTabBatch.setOnClickListener {
            selectedTab = TAB_BATCH
            renderCurrentTab()
        }
        binding.encryptedBtnUp.setOnClickListener {
            navigateUpTree()
        }
        binding.encryptedBtnDecryptFolder.setOnClickListener {
            decryptCurrentFolderFiles()
        }
        binding.encryptedEmptyPlaceholder.setTextColor(getProperTextColor())
        binding.encryptedBreadcrumbText.setTextColor(getProperTextColor())
        binding.encryptedProgressLabel.setTextColor(getProperTextColor())
        binding.encryptedPermissionText.setTextColor(getProperTextColor())
        updateTabButtonsStyle()
    }

    private fun updatePermissionBanner() {
        val needsAllFiles = isRPlus() && !isExternalStorageManager()
        binding.encryptedPermissionBanner.beVisibleIf(needsAllFiles)
    }

    private fun updateTabButtonsStyle() {
        val primary = getProperPrimaryColor()
        val normalText = getProperTextColor()
        if (selectedTab == TAB_BROWSE) {
            binding.encryptedTabBrowse.alpha = 1f
            binding.encryptedTabBrowse.setTextColor(primary)
            binding.encryptedTabBatch.alpha = 0.65f
            binding.encryptedTabBatch.setTextColor(normalText)
        } else {
            binding.encryptedTabBrowse.alpha = 0.65f
            binding.encryptedTabBrowse.setTextColor(normalText)
            binding.encryptedTabBatch.alpha = 1f
            binding.encryptedTabBatch.setTextColor(primary)
        }
    }

    private fun refreshAllData() {
        updatePermissionBanner()
        setBusy(true, getString(R.string.encrypted_scanning), 0, 0)
        ensureBackgroundThread {
            val found = scanEncryptedFilesOnStorage()
            runOnUiThread {
                allEncryptedFiles.clear()
                allEncryptedFiles.addAll(found)
                setBusy(false, "", 0, 0)
                renderCurrentTab()
            }
        }
        getCachedDirectories(false, false) { dirs ->
            val filtered = dirs.filter { dir ->
                val f = File(dir.path)
                f.exists() && f.isDirectory && !f.name.equals(MyFileEncryptCodec.ENCRYPTED_SUBDIR_NAME, ignoreCase = true)
            }.sortedBy { it.name.lowercase(Locale.getDefault()) }
            runOnUiThread {
                mediaDirectories.clear()
                mediaDirectories.addAll(filtered)
                if (selectedTab == TAB_BATCH) {
                    renderCurrentTab()
                }
            }
        }
    }

    private fun scanEncryptedFilesOnStorage(): List<File> {
        val roots = LinkedHashSet<File>()
        if (internalStoragePath.isNotEmpty()) roots.add(File(internalStoragePath))
        if (sdCardPath.isNotEmpty()) roots.add(File(sdCardPath))

        val results = ArrayList<File>()
        val skippedTopDirs = setOf("Android", ".thumbnails", ".trash", ".Trash")

        fun walk(dir: File, depth: Int) {
            if (depth > 8 || !dir.exists() || !dir.isDirectory) return
            val children = dir.listFiles() ?: return
            for (child in children) {
                val name = child.name
                if (depth == 0 && skippedTopDirs.contains(name)) continue
                if (child.isDirectory) {
                    if (name == ".thumbnails") continue
                    walk(child, depth + 1)
                } else if (child.isFile && MyFileEncryptCodec.isEncryptedFileName(name)) {
                    results.add(child)
                }
            }
        }

        roots.forEach { walk(it, 0) }
        return results.sortedBy { it.absolutePath.lowercase(Locale.ROOT) }
    }

    private fun navigateUpTree() {
        val slash = currentTreePath.lastIndexOf('/')
        currentTreePath = if (slash > 0) currentTreePath.substring(0, slash) else ""
        renderCurrentTab()
    }

    private fun relativePathOf(file: File): String {
        val abs = file.absolutePath
        val intRoot = internalStoragePath.trimEnd('/')
        if (intRoot.isNotEmpty() && abs.startsWith("$intRoot/")) {
            return abs.removePrefix("$intRoot/")
        }
        val sdRoot = sdCardPath.trimEnd('/')
        if (sdRoot.isNotEmpty() && abs.startsWith("$sdRoot/")) {
            return "SD/${abs.removePrefix("$sdRoot/")}"
        }
        return abs.trimStart('/')
    }

    private fun renderCurrentTab() {
        updateTabButtonsStyle()
        if (selectedTab == TAB_BROWSE) {
            renderBrowseTree()
        } else {
            renderBatchDirectories()
        }
    }

    private fun renderBrowseTree() {
        val prefix = if (currentTreePath.isEmpty()) "" else "$currentTreePath/"
        val folderCounts = LinkedHashMap<String, Int>()
        val directFiles = ArrayList<File>()

        for (file in allEncryptedFiles) {
            val rel = relativePathOf(file)
            if (prefix.isNotEmpty() && !rel.startsWith(prefix)) continue
            val rest = rel.removePrefix(prefix)
            val slash = rest.indexOf('/')
            if (slash > 0) {
                val childDirName = rest.substring(0, slash)
                folderCounts[childDirName] = (folderCounts[childDirName] ?: 0) + 1
            } else if (rest.isNotEmpty()) {
                directFiles.add(file)
            }
        }

        // Collapse single-child intermediate paths when there are no direct files at root
        val entries = ArrayList<UiEntry>()
        folderCounts.entries
            .sortedBy { it.key.lowercase(Locale.getDefault()) }
            .forEach { (dirName, count) ->
                val nextPath = if (currentTreePath.isEmpty()) dirName else "$currentTreePath/$dirName"
                entries.add(UiEntry.FolderNode(name = dirName, fullRelPath = nextPath, fileCount = count))
            }
        directFiles.sortedBy { it.name.lowercase(Locale.getDefault()) }.forEach { file ->
            entries.add(UiEntry.EncryptedFileNode(file = file, isSecret = MyFileEncryptCodec.isSecretLevelFile(file)))
        }

        binding.encryptedBreadcrumbBar.beVisibleIf(allEncryptedFiles.isNotEmpty())
        binding.encryptedBtnUp.beVisibleIf(currentTreePath.isNotEmpty())
        binding.encryptedBreadcrumbText.text = if (currentTreePath.isEmpty()) {
            getString(R.string.encrypted_root_label, allEncryptedFiles.size)
        } else {
            currentTreePath
        }
        binding.encryptedBtnDecryptFolder.beVisibleIf(directFiles.isNotEmpty())

        listAdapter.submit(entries)
        binding.encryptedEmptyPlaceholder.text = getString(R.string.encrypted_empty_browse)
        binding.encryptedEmptyPlaceholder.beVisibleIf(entries.isEmpty())
    }

    private fun renderBatchDirectories() {
        binding.encryptedBreadcrumbBar.beGone()
        val entries = mediaDirectories.map { UiEntry.MediaDirNode(it) }
        listAdapter.submit(entries)
        binding.encryptedEmptyPlaceholder.text = getString(R.string.encrypted_empty_batch)
        binding.encryptedEmptyPlaceholder.beVisibleIf(entries.isEmpty())
    }

    private fun setBusy(busy: Boolean, label: String, current: Int, total: Int) {
        isBusy.set(busy)
        binding.encryptedProgressHolder.beVisibleIf(busy)
        binding.encryptedProgressLabel.text = label
        if (total > 0) {
            binding.encryptedProgressBar.isIndeterminate = false
            binding.encryptedProgressBar.max = total
            binding.encryptedProgressBar.progress = current
        } else {
            binding.encryptedProgressBar.isIndeterminate = true
        }
    }

    private fun showDecryptDialog(
        title: String,
        hint: String,
        showShredOption: Boolean,
        positiveLabelRes: Int,
        onConfirm: (password: String, shredAfter: Boolean) -> Unit,
    ) {
        val dlgBinding = DialogDecryptPasswordBinding.inflate(LayoutInflater.from(this))
        dlgBinding.decryptTargetHint.text = hint
        dlgBinding.decryptShredCheckbox.beVisibleIf(showShredOption)
        EncryptFileDialogHelper.applyPasswordMask(dlgBinding.decryptPasswordInput, false)
        dlgBinding.decryptShowPasswordCheckbox.setOnCheckedChangeListener { _, checked ->
            EncryptFileDialogHelper.applyPasswordMask(dlgBinding.decryptPasswordInput, checked)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(dlgBinding.root)
            .setPositiveButton(positiveLabelRes, null)
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pwd = dlgBinding.decryptPasswordInput.text?.toString().orEmpty()
                if (pwd.isEmpty()) {
                    toast(R.string.encrypted_password_empty)
                    return@setOnClickListener
                }
                val shred = showShredOption && dlgBinding.decryptShredCheckbox.isChecked
                dialog.dismiss()
                onConfirm(pwd, shred)
            }
        }
        dialog.show()
    }

    private fun previewEncryptedFile(file: File) {
        if (isBusy.get()) return
        val plainName = MyFileEncryptCodec.decryptedFileName(file.name)
        val ext = plainName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val isImage = ext in setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif", "avif")
        val isVideo = ext in setOf("mp4", "mkv", "mov", "webm", "avi", "3gp", "m4v")

        showDecryptDialog(
            title = getString(R.string.encrypted_preview_action),
            hint = plainName,
            showShredOption = false,
            positiveLabelRes = R.string.encrypted_preview_action,
        ) { password, _ ->
            if (isImage) {
                previewImageInMemory(file, plainName, password)
            } else if (isVideo) {
                previewVideoViaTempCache(file, plainName, password)
            } else {
                toast(R.string.encrypted_preview_unsupported)
            }
        }
    }

    private fun previewImageInMemory(file: File, plainName: String, password: String) {
        setBusy(true, getString(R.string.encrypted_decrypting_preview), 0, 0)
        ensureBackgroundThread {
            try {
                val baos = ByteArrayOutputStream()
                FileInputStream(file).use { input ->
                    MyFileEncryptCodec.decryptStreamAdaptive(input, baos, password)
                }
                val bytes = baos.toByteArray()
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
                while (maxSide / sample > 2400) sample *= 2
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                bytes.fill(0)
                runOnUiThread {
                    setBusy(false, "", 0, 0)
                    if (bmp == null) {
                        toast(R.string.encrypted_preview_decode_failed)
                    } else {
                        showFullscreenImagePreview(plainName, bmp)
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    setBusy(false, "", 0, 0)
                    toast(getString(R.string.encrypted_decrypt_failed, t.message ?: t.javaClass.simpleName), Toast.LENGTH_LONG)
                }
            }
        }
    }

    private fun showFullscreenImagePreview(title: String, bitmap: Bitmap) {
        val dlgBinding = DialogEncryptedImagePreviewBinding.inflate(LayoutInflater.from(this))
        dlgBinding.previewTitle.text = title
        dlgBinding.previewGestureImage.setImageBitmap(bitmap)

        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.setContentView(dlgBinding.root)
        dlgBinding.previewCloseBtn.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            dlgBinding.previewGestureImage.setImageDrawable(null)
            if (!bitmap.isRecycled) bitmap.recycle()
        }
        dialog.show()
    }

    private fun previewVideoViaTempCache(file: File, plainName: String, password: String) {
        setBusy(true, getString(R.string.encrypted_decrypting_preview), 0, 0)
        ensureBackgroundThread {
            val previewDir = File(cacheDir, "encrypted_preview").apply { mkdirs() }
            val tempFile = File(previewDir, "pv_${System.currentTimeMillis()}_$plainName")
            try {
                FileInputStream(file).use { input ->
                    FileOutputStream(tempFile).buffered(256 * 1024).use { output ->
                        MyFileEncryptCodec.decryptStreamAdaptive(input, output, password)
                    }
                }
                synchronized(tempPreviewFiles) { tempPreviewFiles.add(tempFile) }
                val uri = FileProvider.getUriForFile(this, "${BuildConfig.APPLICATION_ID}.provider", tempFile)
                runOnUiThread {
                    setBusy(false, "", 0, 0)
                    val playIntent = Intent(this, VideoPlayerActivity::class.java).apply {
                        setDataAndType(uri, "video/*")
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
                FastFileShredder.shredFile(tempFile, null)
                runOnUiThread {
                    setBusy(false, "", 0, 0)
                    toast(getString(R.string.encrypted_decrypt_failed, t.message ?: t.javaClass.simpleName), Toast.LENGTH_LONG)
                }
            }
        }
    }

    private fun shredTempPreviewFiles() {
        val copy = synchronized(tempPreviewFiles) {
            val list = ArrayList(tempPreviewFiles)
            tempPreviewFiles.clear()
            list
        }
        val previewDir = File(cacheDir, "encrypted_preview")
        ensureBackgroundThread {
            copy.forEach { FastFileShredder.shredFile(it, null) }
            previewDir.listFiles()?.forEach { FastFileShredder.shredFile(it, null) }
        }
    }

    private fun decryptSingleFile(file: File) {
        if (isBusy.get()) return
        if (!EncryptFileDialogHelper.ensureAllFilesAccessOrPrompt(this)) return
        showDecryptDialog(
            title = getString(R.string.encrypted_decrypt_action),
            hint = file.name,
            showShredOption = true,
            positiveLabelRes = R.string.encrypted_decrypt_action,
        ) { password, shredAfter ->
            setBusy(true, getString(R.string.encrypted_decrypting_file, file.name), 0, 0)
            ensureBackgroundThread {
                try {
                    val restored = MyFileEncryptCodec.decryptFileToParent(file, password)
                    MediaScannerConnection.scanFile(applicationContext, arrayOf(restored.absolutePath), null, null)
                    if (shredAfter) {
                        FastFileShredder.shredFile(file, applicationContext)
                        deleteEmptyEncryptedDir(file.parentFile)
                    }
                    runOnUiThread {
                        setBusy(false, "", 0, 0)
                        toast(getString(R.string.encrypted_decrypt_done, restored.name), Toast.LENGTH_LONG)
                        refreshAllData()
                    }
                } catch (t: Throwable) {
                    runOnUiThread {
                        setBusy(false, "", 0, 0)
                        toast(getString(R.string.encrypted_decrypt_failed, t.message ?: t.javaClass.simpleName), Toast.LENGTH_LONG)
                    }
                }
            }
        }
    }

    private fun decryptCurrentFolderFiles() {
        if (isBusy.get()) return
        if (!EncryptFileDialogHelper.ensureAllFilesAccessOrPrompt(this)) return
        val prefix = if (currentTreePath.isEmpty()) "" else "$currentTreePath/"
        val targets = allEncryptedFiles.filter { file ->
            val rel = relativePathOf(file)
            if (prefix.isNotEmpty() && !rel.startsWith(prefix)) return@filter false
            val rest = rel.removePrefix(prefix)
            rest.isNotEmpty() && !rest.contains('/')
        }
        if (targets.isEmpty()) return

        showDecryptDialog(
            title = getString(R.string.encrypted_decrypt_folder),
            hint = getString(R.string.encrypted_decrypt_folder_hint, targets.size),
            showShredOption = true,
            positiveLabelRes = R.string.encrypted_decrypt_action,
        ) { password, shredAfter ->
            setBusy(true, getString(R.string.encrypted_batch_progress, 0, targets.size), 0, targets.size)
            ensureBackgroundThread {
                var ok = 0
                var fail = 0
                var lastErr = ""
                val restoredPaths = ArrayList<String>()
                targets.forEachIndexed { idx, file ->
                    try {
                        val restored = MyFileEncryptCodec.decryptFileToParent(file, password)
                        restoredPaths.add(restored.absolutePath)
                        if (shredAfter) {
                            FastFileShredder.shredFile(file, applicationContext)
                        }
                        ok++
                    } catch (t: Throwable) {
                        fail++
                        lastErr = t.message ?: t.javaClass.simpleName
                    }
                    runOnUiThread {
                        setBusy(true, getString(R.string.encrypted_batch_progress, idx + 1, targets.size), idx + 1, targets.size)
                    }
                }
                if (shredAfter) {
                    targets.mapNotNull { it.parentFile }.distinct().forEach { deleteEmptyEncryptedDir(it) }
                }
                if (restoredPaths.isNotEmpty()) {
                    MediaScannerConnection.scanFile(applicationContext, restoredPaths.toTypedArray(), null, null)
                }
                runOnUiThread {
                    setBusy(false, "", 0, 0)
                    val summary = if (fail == 0) {
                        getString(R.string.encrypted_batch_decrypt_done, ok)
                    } else {
                        getString(R.string.encrypted_batch_decrypt_partial, ok, fail, lastErr)
                    }
                    toast(summary, Toast.LENGTH_LONG)
                    refreshAllData()
                }
            }
        }
    }

    private fun deleteEmptyEncryptedDir(dir: File?) {
        if (dir == null || !dir.exists() || !dir.isDirectory) return
        if (!dir.name.equals(MyFileEncryptCodec.ENCRYPTED_SUBDIR_NAME, ignoreCase = true)) return
        val remaining = dir.listFiles()?.filter { it.name != ".nomedia" }.orEmpty()
        if (remaining.isEmpty()) {
            dir.deleteRecursively()
        }
    }

    private fun confirmShredEncryptedFile(file: File) {
        if (isBusy.get()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.encrypted_shred_confirm_title)
            .setMessage(getString(R.string.encrypted_shred_confirm_msg, file.name))
            .setPositiveButton(org.fossify.commons.R.string.delete) { _, _ ->
                ensureBackgroundThread {
                    val deleted = FastFileShredder.shredFile(file, applicationContext)
                    runOnUiThread {
                        toast(if (deleted) R.string.encrypted_shred_done else org.fossify.commons.R.string.unknown_error_occurred)
                        refreshAllData()
                    }
                }
            }
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .show()
    }

    private fun batchEncryptDirectory(dir: Directory) {
        if (isBusy.get()) return
        if (!EncryptFileDialogHelper.ensureAllFilesAccessOrPrompt(this)) return
        val folder = File(dir.path)
        if (!folder.exists() || !folder.isDirectory) {
            toast(R.string.encrypted_source_missing)
            return
        }
        val filesToEncrypt = folder.listFiles()?.filter {
            it.isFile && !it.name.startsWith('.') && !MyFileEncryptCodec.isEncryptedFileName(it.name)
        }.orEmpty()
        if (filesToEncrypt.isEmpty()) {
            toast(R.string.encrypted_dir_no_plain_files)
            return
        }
        val outDir = MyFileEncryptCodec.encryptedFolderFor(folder)
        val hint = getString(R.string.encrypted_batch_target_hint, dir.name, filesToEncrypt.size, outDir.absolutePath)
        EncryptFileDialogHelper.showEncryptOptionsDialog(
            activity = this,
            title = getString(R.string.encrypted_batch_dialog_title),
            targetHint = hint,
        ) { options ->
            setBusy(true, getString(R.string.encrypted_batch_progress, 0, filesToEncrypt.size), 0, filesToEncrypt.size)
            ensureBackgroundThread {
                val pwdChars = options.password.toCharArray()
                var ok = 0
                var fail = 0
                var lastErr = ""
                try {
                    val reusedSalt = MyFileEncryptCodec.generateSalt()
                    val reusedKey = MyFileEncryptCodec.deriveKeyPBKDF2(pwdChars, reusedSalt)
                    filesToEncrypt.forEachIndexed { idx, src ->
                        try {
                            MyFileEncryptCodec.encryptFileToSubfolder(
                                source = src,
                                password = pwdChars,
                                secretLevel = options.secretLevel,
                                reusedKey = reusedKey,
                                reusedSalt = reusedSalt,
                            )
                            if (options.shredOriginal) {
                                FastFileShredder.shredFile(src, applicationContext)
                            }
                            ok++
                        } catch (t: Throwable) {
                            fail++
                            lastErr = t.message ?: t.javaClass.simpleName
                        }
                        runOnUiThread {
                            setBusy(
                                true,
                                getString(R.string.encrypted_batch_progress, idx + 1, filesToEncrypt.size),
                                idx + 1,
                                filesToEncrypt.size,
                            )
                        }
                    }
                } catch (t: Throwable) {
                    fail = filesToEncrypt.size
                    lastErr = t.message ?: t.javaClass.simpleName
                } finally {
                    pwdChars.fill('\u0000')
                }
                runOnUiThread {
                    setBusy(false, "", 0, 0)
                    val summary = if (fail == 0) {
                        getString(R.string.encrypted_batch_encrypt_done, ok)
                    } else {
                        getString(R.string.encrypted_batch_encrypt_partial, ok, fail, lastErr)
                    }
                    toast(summary, Toast.LENGTH_LONG)
                    selectedTab = TAB_BROWSE
                    refreshAllData()
                }
            }
        }
    }

    private sealed class UiEntry {
        data class FolderNode(val name: String, val fullRelPath: String, val fileCount: Int) : UiEntry()
        data class EncryptedFileNode(val file: File, val isSecret: Boolean) : UiEntry()
        data class MediaDirNode(val directory: Directory) : UiEntry()
    }

    private inner class EntryAdapter : RecyclerView.Adapter<EntryAdapter.Holder>() {
        private val items = ArrayList<UiEntry>()

        fun submit(newItems: List<UiEntry>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val itemBinding = ItemEncryptedEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(itemBinding)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(items[position])
        }

        override fun getItemCount(): Int = items.size

        inner class Holder(private val b: ItemEncryptedEntryBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(entry: UiEntry) {
                val textColor = getProperTextColor()
                val primaryColor = getProperPrimaryColor()
                b.encryptedItemTitle.setTextColor(textColor)
                b.encryptedItemSubtitle.setTextColor(textColor)
                b.encryptedItemBadge.setTextColor(primaryColor)
                b.encryptedItemActionPrimary.setTextColor(primaryColor)
                b.encryptedItemActionSecondary.setTextColor(textColor)

                when (entry) {
                    is UiEntry.FolderNode -> {
                        b.encryptedItemBadge.text = "DIR"
                        b.encryptedItemTitle.text = entry.name
                        b.encryptedItemSubtitle.text = getString(R.string.encrypted_folder_count, entry.fileCount)
                        b.encryptedItemActionPrimary.beGone()
                        b.encryptedItemActionSecondary.beGone()
                        b.root.setOnClickListener {
                            currentTreePath = entry.fullRelPath
                            renderCurrentTab()
                        }
                        b.root.setOnLongClickListener(null)
                    }
                    is UiEntry.EncryptedFileNode -> {
                        b.encryptedItemBadge.text = if (entry.isSecret) "SEC2" else "GCM2"
                        b.encryptedItemTitle.text = MyFileEncryptCodec.decryptedFileName(entry.file.name)
                        val sizeStr = Formatter.formatShortFileSize(this@EncryptedFilesActivity, entry.file.length())
                        b.encryptedItemSubtitle.text = "${entry.file.name} · $sizeStr"
                        b.encryptedItemActionPrimary.beVisible()
                        b.encryptedItemActionPrimary.text = getString(R.string.encrypted_decrypt_action)
                        b.encryptedItemActionPrimary.setOnClickListener { decryptSingleFile(entry.file) }

                        b.encryptedItemActionSecondary.beVisible()
                        b.encryptedItemActionSecondary.text = getString(org.fossify.commons.R.string.delete)
                        b.encryptedItemActionSecondary.setOnClickListener { confirmShredEncryptedFile(entry.file) }

                        b.root.setOnClickListener { previewEncryptedFile(entry.file) }
                        b.root.setOnLongClickListener {
                            confirmShredEncryptedFile(entry.file)
                            true
                        }
                    }
                    is UiEntry.MediaDirNode -> {
                        b.encryptedItemBadge.text = "${entry.directory.mediaCnt}"
                        b.encryptedItemTitle.text = entry.directory.name
                        b.encryptedItemSubtitle.text = entry.directory.path
                        b.encryptedItemActionPrimary.beVisible()
                        b.encryptedItemActionPrimary.text = getString(R.string.encrypted_encrypt_dir_action)
                        b.encryptedItemActionPrimary.setOnClickListener { batchEncryptDirectory(entry.directory) }
                        b.encryptedItemActionSecondary.beGone()
                        b.root.setOnClickListener { batchEncryptDirectory(entry.directory) }
                        b.root.setOnLongClickListener(null)
                    }
                }
            }
        }
    }

    companion object {
        private const val TAB_BROWSE = 0
        private const val TAB_BATCH = 1
    }
}
