package org.fossify.gallery.activities

import android.app.Dialog
import android.content.ContentUris
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.format.Formatter
import android.util.Size
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.deleteFiles
import org.fossify.commons.extensions.getContrastColor
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.recycleBinPath
import org.fossify.commons.extensions.toFileDirItem
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.models.FileDirItem
import org.fossify.gallery.R
import org.fossify.gallery.databinding.ActivitySimilarPhotosBinding
import org.fossify.gallery.databinding.DialogEncryptedImagePreviewBinding
import org.fossify.gallery.databinding.ItemSimilarGroupBinding
import org.fossify.gallery.databinding.ItemSimilarPhotoBinding
import org.fossify.gallery.extensions.config
import org.fossify.gallery.extensions.getFavoritePaths
import org.fossify.gallery.extensions.movePathsInRecycleBin
import org.fossify.gallery.similar.PhotoSignature
import org.fossify.gallery.similar.SimilarGroup
import org.fossify.gallery.similar.SimilarPhotoEngine
import org.fossify.gallery.similar.SimilarityPreset
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class SimilarPhotosActivity : SimpleActivity() {

    private val binding by viewBinding(ActivitySimilarPhotosBinding::inflate)

    private var currentPreset = SimilarityPreset.STANDARD
    private val isScanning = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private var hasScannedOnce = false

    private val photoById = HashMap<Long, LocalPhotoItem>()
    private val cachedSignatures = ArrayList<PhotoSignature>()
    private val currentGroups = ArrayList<SimilarGroup>()
    private val selectedIds = LinkedHashSet<Long>()

    private lateinit var groupAdapter: GroupAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        binding.similarCoordinator.setBackgroundColor(getProperBackgroundColor())

        setupEdgeToEdge(
            padTopSystem = listOf(binding.similarAppbar),
            padBottomSystem = listOf(binding.similarBottomBar, binding.similarGroupsList)
        )
        setupMaterialScrollListener(binding.similarGroupsList, binding.similarAppbar)

        groupAdapter = GroupAdapter()
        binding.similarGroupsList.layoutManager = LinearLayoutManager(this)
        binding.similarGroupsList.adapter = groupAdapter

        setupControls()
        updatePresetStyles()
        updateUiState()
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.similarAppbar, NavigationIcon.Arrow)
    }

    override fun onDestroy() {
        cancelRequested.set(true)
        super.onDestroy()
    }

    private fun setupControls() {
        val textColor = getProperTextColor()
        val primaryColor = getProperPrimaryColor()
        val primaryContrast = primaryColor.getContrastColor()
        binding.similarEmptyHint.setTextColor(textColor)
        binding.similarProgressText.setTextColor(textColor)
        binding.similarSummaryText.setTextColor(textColor)
        binding.similarSelectedInfo.setTextColor(textColor)
        binding.similarScanBtn.setBackgroundColor(primaryColor)
        binding.similarScanBtn.setTextColor(primaryContrast)
        binding.similarSelectExtrasBtn.setBackgroundColor(primaryColor)
        binding.similarSelectExtrasBtn.setTextColor(primaryContrast)
        binding.similarClearSelectionBtn.setTextColor(textColor)
        binding.similarDeleteSelectedBtn.setBackgroundColor(primaryColor)
        binding.similarDeleteSelectedBtn.setTextColor(primaryContrast)

        binding.similarPresetStrict.setOnClickListener { switchPreset(SimilarityPreset.STRICT) }
        binding.similarPresetStandard.setOnClickListener { switchPreset(SimilarityPreset.STANDARD) }
        binding.similarPresetLoose.setOnClickListener { switchPreset(SimilarityPreset.LOOSE) }

        binding.similarScanBtn.setOnClickListener {
            if (isScanning.get()) {
                cancelRequested.set(true)
                binding.similarScanBtn.isEnabled = false
            } else {
                startManualScan()
            }
        }

        binding.similarSelectExtrasBtn.setOnClickListener {
            selectedIds.clear()
            for (group in currentGroups) {
                for (id in group.memberIds) {
                    if (id != group.recommendedKeepId) {
                        selectedIds.add(id)
                    }
                }
            }
            groupAdapter.notifyDataSetChanged()
            updateSelectionBar()
        }

        binding.similarClearSelectionBtn.setOnClickListener {
            selectedIds.clear()
            groupAdapter.notifyDataSetChanged()
            updateSelectionBar()
        }

        binding.similarDeleteSelectedBtn.setOnClickListener {
            confirmDeleteSelected()
        }
    }

    private fun switchPreset(preset: SimilarityPreset) {
        if (currentPreset == preset) return
        currentPreset = preset
        updatePresetStyles()
        if (hasScannedOnce && !isScanning.get()) {
            reclusterCachedSignatures()
        }
    }

    private fun updatePresetStyles() {
        val primary = getProperPrimaryColor()
        val normal = getProperTextColor()
        val map = listOf(
            SimilarityPreset.STRICT to binding.similarPresetStrict,
            SimilarityPreset.STANDARD to binding.similarPresetStandard,
            SimilarityPreset.LOOSE to binding.similarPresetLoose,
        )
        map.forEach { (preset, btn) ->
            val active = preset == currentPreset
            btn.setTextColor(if (active) primary else normal)
            btn.alpha = if (active) 1f else 0.6f
        }
    }

    private fun startManualScan() {
        if (!isScanning.compareAndSet(false, true)) return
        cancelRequested.set(false)
        selectedIds.clear()
        currentGroups.clear()
        groupAdapter.notifyDataSetChanged()

        binding.similarScanBtn.text = getString(R.string.similar_cancel_scan)
        binding.similarProgressHolder.beVisible()
        binding.similarProgressBar.isIndeterminate = true
        binding.similarProgressText.text = getString(R.string.similar_loading_photos)
        binding.similarEmptyHint.beGone()
        binding.similarSummaryText.beGone()
        updateSelectionBar()

        ensureBackgroundThread {
            val favoritePaths = getFavoritePaths().toHashSet()
            val photos = queryLocalImages(favoritePaths)
            val total = photos.size
            val sigs = ArrayList<PhotoSignature>(total)
            val map = HashMap<Long, LocalPhotoItem>(total)

            runOnUiThread {
                binding.similarProgressBar.isIndeterminate = false
                binding.similarProgressBar.max = maxOf(1, total)
                binding.similarProgressBar.progress = 0
            }

            for ((index, photo) in photos.withIndex()) {
                if (cancelRequested.get()) break
                map[photo.id] = photo
                val luma = decodeLuma32x32(photo)
                if (luma != null) {
                    val pHash = SimilarPhotoEngine.computePHash(luma)
                    val ar = if (photo.width > 0 && photo.height > 0) {
                        photo.width.toFloat() / photo.height.toFloat()
                    } else 0f
                    sigs.add(
                        PhotoSignature(
                            id = photo.id,
                            pHash = pHash,
                            aspectRatio = ar,
                            luma = luma,
                            width = photo.width,
                            height = photo.height,
                            size = photo.size,
                            isFavorite = photo.isFavorite,
                            mimeType = photo.mimeType,
                        )
                    )
                }
                if (index % 15 == 0 || index == total - 1) {
                    val done = index + 1
                    runOnUiThread {
                        binding.similarProgressBar.progress = done
                        binding.similarProgressText.text = getString(R.string.similar_analyzing_progress, done, total)
                    }
                }
            }

            val wasCancelled = cancelRequested.get()
            val groups = if (wasCancelled) emptyList() else SimilarPhotoEngine.groupSimilar(sigs, currentPreset)

            runOnUiThread {
                isScanning.set(false)
                binding.similarScanBtn.isEnabled = true
                binding.similarProgressHolder.beGone()
                if (!wasCancelled) {
                    hasScannedOnce = true
                    photoById.clear()
                    photoById.putAll(map)
                    cachedSignatures.clear()
                    cachedSignatures.addAll(sigs)
                    currentGroups.clear()
                    currentGroups.addAll(groups)
                    selectedIds.clear()
                }
                groupAdapter.notifyDataSetChanged()
                updateUiState()
            }
        }
    }

    private fun reclusterCachedSignatures() {
        selectedIds.clear()
        binding.similarProgressHolder.beVisible()
        binding.similarProgressBar.isIndeterminate = true
        binding.similarProgressText.text = getString(R.string.similar_clustering)
        ensureBackgroundThread {
            val snapshot = ArrayList(cachedSignatures)
            val groups = SimilarPhotoEngine.groupSimilar(snapshot, currentPreset)
            runOnUiThread {
                binding.similarProgressHolder.beGone()
                currentGroups.clear()
                currentGroups.addAll(groups)
                groupAdapter.notifyDataSetChanged()
                updateUiState()
            }
        }
    }

    private fun updateUiState() {
        binding.similarScanBtn.text = if (hasScannedOnce) {
            getString(R.string.similar_rescan)
        } else {
            getString(R.string.similar_start_scan)
        }
        val hasGroups = currentGroups.isNotEmpty()
        binding.similarQuickSelectBar.beVisibleIf(hasGroups)
        binding.similarSummaryText.beVisibleIf(hasScannedOnce)
        if (hasScannedOnce) {
            val totalInGroups = currentGroups.sumOf { it.memberIds.size }
            binding.similarSummaryText.text = getString(
                R.string.similar_summary_format,
                cachedSignatures.size,
                currentGroups.size,
                totalInGroups,
            )
        }

        if (!hasScannedOnce) {
            binding.similarEmptyHint.text = getString(R.string.similar_idle_hint)
            binding.similarEmptyHint.beVisible()
        } else if (!hasGroups) {
            binding.similarEmptyHint.text = getString(R.string.similar_no_matches)
            binding.similarEmptyHint.beVisible()
        } else {
            binding.similarEmptyHint.beGone()
        }
        updateSelectionBar()
    }

    private fun updateSelectionBar() {
        val count = selectedIds.size
        binding.similarBottomBar.beVisibleIf(count > 0)
        if (count > 0) {
            val bytes = selectedIds.sumOf { photoById[it]?.size ?: 0L }
            val sizeText = Formatter.formatShortFileSize(this, bytes)
            binding.similarSelectedInfo.text = getString(R.string.similar_selected_summary, count, sizeText)
        }
    }

    private fun queryLocalImages(favoritePaths: HashSet<String>): List<LocalPhotoItem> {
        val result = ArrayList<LocalPhotoItem>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DATA,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.MIME_TYPE,
        )
        val excludedFolders = config.excludedFolders
        val binPath = recycleBinPath

        contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            "${MediaStore.Images.Media.DATE_MODIFIED} DESC"
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val dataIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATA)
            val wIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
            val hIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)
            val sizeIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val mimeIdx = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)

            while (cursor.moveToNext()) {
                val path = cursor.getString(dataIdx) ?: continue
                if (path.startsWith(binPath)) continue
                val file = File(path)
                if (file.name.startsWith('.')) continue
                if (excludedFolders.any { path.startsWith(it, ignoreCase = true) }) continue
                if (!file.exists()) continue

                val id = cursor.getLong(idIdx)
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                val width = cursor.getInt(wIdx)
                val height = cursor.getInt(hIdx)
                val size = cursor.getLong(sizeIdx).takeIf { it > 0L } ?: file.length()
                val mime = cursor.getString(mimeIdx) ?: "image/*"
                result.add(
                    LocalPhotoItem(
                        id = id,
                        uri = uri,
                        path = path,
                        width = width,
                        height = height,
                        size = size,
                        mimeType = mime,
                        isFavorite = favoritePaths.contains(path),
                    )
                )
            }
        }
        return result
    }

    private fun decodeLuma32x32(photo: LocalPhotoItem): ByteArray? {
        var bitmap: Bitmap? = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                bitmap = runCatching {
                    contentResolver.loadThumbnail(photo.uri, Size(64, 64), null)
                }.getOrNull()
            }
            if (bitmap == null) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(photo.path, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                var sample = 1
                val minSide = minOf(bounds.outWidth, bounds.outHeight)
                while (minSide / (sample * 2) >= 64) sample *= 2
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                bitmap = BitmapFactory.decodeFile(photo.path, opts)
            }
            val src = bitmap ?: return null
            val scaled = Bitmap.createScaledBitmap(
                src,
                SimilarPhotoEngine.LUMA_SIZE,
                SimilarPhotoEngine.LUMA_SIZE,
                true,
            )
            val pixels = IntArray(SimilarPhotoEngine.LUMA_SIZE * SimilarPhotoEngine.LUMA_SIZE)
            scaled.getPixels(
                pixels,
                0,
                SimilarPhotoEngine.LUMA_SIZE,
                0,
                0,
                SimilarPhotoEngine.LUMA_SIZE,
                SimilarPhotoEngine.LUMA_SIZE,
            )
            if (scaled !== src) scaled.recycle()
            val luma = ByteArray(pixels.size)
            for (i in pixels.indices) {
                val c = pixels[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                luma[i] = ((299 * r + 587 * g + 114 * b) / 1000).toByte()
            }
            return luma
        } catch (_: Throwable) {
            return null
        } finally {
            bitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun openFullscreenPreview(photo: LocalPhotoItem) {
        ensureBackgroundThread {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(photo.path, bounds)
            var sample = 1
            val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
            while (maxSide / sample > 2048) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeFile(photo.path, opts)
            runOnUiThread {
                if (bmp == null) {
                    toast(R.string.failed_to_load_media)
                    return@runOnUiThread
                }
                val dlgBinding = DialogEncryptedImagePreviewBinding.inflate(LayoutInflater.from(this))
                val sizeStr = Formatter.formatShortFileSize(this, photo.size)
                dlgBinding.previewTitle.text = "${File(photo.path).name} (${photo.width}×${photo.height} · $sizeStr)"
                dlgBinding.previewGestureImage.setImageBitmap(bmp)

                fun refreshToggleBtn() {
                    val isSel = selectedIds.contains(photo.id)
                    dlgBinding.previewActionBtn.beVisible()
                    dlgBinding.previewActionBtn.text = getString(
                        if (isSel) R.string.similar_unselect_action else R.string.similar_select_action
                    )
                }
                refreshToggleBtn()
                dlgBinding.previewActionBtn.setOnClickListener {
                    if (selectedIds.contains(photo.id)) {
                        selectedIds.remove(photo.id)
                    } else {
                        selectedIds.add(photo.id)
                    }
                    refreshToggleBtn()
                    groupAdapter.notifyDataSetChanged()
                    updateSelectionBar()
                }

                val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
                dialog.setContentView(dlgBinding.root)
                dlgBinding.previewCloseBtn.setOnClickListener { dialog.dismiss() }
                dialog.setOnDismissListener {
                    dlgBinding.previewGestureImage.setImageDrawable(null)
                    if (!bmp.isRecycled) bmp.recycle()
                }
                dialog.show()
            }
        }
    }

    private fun confirmDeleteSelected() {
        val idsToDelete = ArrayList(selectedIds)
        if (idsToDelete.isEmpty()) return
        val items = idsToDelete.mapNotNull { photoById[it] }
        if (items.isEmpty()) return

        val useBin = config.useRecycleBin && !config.tempSkipRecycleBin
        val msg = getString(
            if (useBin) R.string.similar_confirm_trash_msg else R.string.similar_confirm_delete_msg,
            items.size,
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.similar_delete_selected)
            .setMessage(msg)
            .setPositiveButton(org.fossify.commons.R.string.yes) { _, _ ->
                executeDelete(items, useBin)
            }
            .setNegativeButton(org.fossify.commons.R.string.no, null)
            .show()
    }

    private fun executeDelete(items: List<LocalPhotoItem>, useBin: Boolean) {
        val fileDirItems = ArrayList<FileDirItem>(items.size)
        val paths = ArrayList<String>(items.size)
        items.forEach {
            val file = File(it.path)
            fileDirItems.add(file.toFileDirItem(applicationContext))
            paths.add(it.path)
        }
        val deletedIds = items.map { it.id }.toHashSet()

        fun afterDeleted(success: Boolean) {
            runOnUiThread {
                if (success) {
                    toast(getString(R.string.similar_deleted_done, items.size), Toast.LENGTH_LONG)
                    deletedIds.forEach { photoById.remove(it) }
                    cachedSignatures.removeAll { deletedIds.contains(it.id) }
                    selectedIds.removeAll(deletedIds)
                    reclusterCachedSignatures()
                } else {
                    toast(org.fossify.commons.R.string.unknown_error_occurred)
                }
            }
        }

        if (useBin) {
            movePathsInRecycleBin(paths) { moved ->
                if (moved) {
                    deleteFiles(fileDirItems) { afterDeleted(it) }
                } else {
                    afterDeleted(false)
                }
            }
        } else {
            deleteFiles(fileDirItems) { afterDeleted(it) }
        }
    }

    private data class LocalPhotoItem(
        val id: Long,
        val uri: Uri,
        val path: String,
        val width: Int,
        val height: Int,
        val size: Long,
        val mimeType: String,
        val isFavorite: Boolean,
    )

    private inner class GroupAdapter : RecyclerView.Adapter<GroupAdapter.GroupHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupHolder {
            val b = ItemSimilarGroupBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return GroupHolder(b)
        }

        override fun onBindViewHolder(holder: GroupHolder, position: Int) {
            holder.bind(currentGroups[position], position + 1)
        }

        override fun getItemCount(): Int = currentGroups.size

        inner class GroupHolder(private val b: ItemSimilarGroupBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(group: SimilarGroup, index: Int) {
                val pct = (group.similarity * 100.0).roundToInt()
                b.similarGroupHeader.setTextColor(getProperTextColor())
                b.similarGroupHeader.text = getString(R.string.similar_group_title, index, group.memberIds.size, pct)

                val members = group.memberIds.mapNotNull { photoById[it] }
                b.similarGroupGrid.layoutManager = GridLayoutManager(this@SimilarPhotosActivity, 3)
                b.similarGroupGrid.adapter = PhotoAdapter(members, group.recommendedKeepId)
            }
        }
    }

    private inner class PhotoAdapter(
        private val members: List<LocalPhotoItem>,
        private val recommendedId: Long,
    ) : RecyclerView.Adapter<PhotoAdapter.PhotoHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PhotoHolder {
            val b = ItemSimilarPhotoBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return PhotoHolder(b)
        }

        override fun onBindViewHolder(holder: PhotoHolder, position: Int) {
            holder.bind(members[position])
        }

        override fun getItemCount(): Int = members.size

        inner class PhotoHolder(private val b: ItemSimilarPhotoBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: LocalPhotoItem) {
                Glide.with(this@SimilarPhotosActivity)
                    .load(item.path)
                    .centerCrop()
                    .into(b.similarPhotoThumb)

                val isSelected = selectedIds.contains(item.id)
                b.similarPhotoBestBadge.beVisibleIf(item.id == recommendedId)
                b.similarPhotoSelectedScrim.beVisibleIf(isSelected)

                val sizeText = Formatter.formatShortFileSize(this@SimilarPhotosActivity, item.size)
                b.similarPhotoMeta.text = "${item.width}×${item.height} · $sizeText"

                b.similarPhotoCheckbox.setOnCheckedChangeListener(null)
                b.similarPhotoCheckbox.isChecked = isSelected
                b.similarPhotoCheckbox.setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedIds.add(item.id) else selectedIds.remove(item.id)
                    b.similarPhotoSelectedScrim.beVisibleIf(checked)
                    updateSelectionBar()
                }

                b.root.setOnClickListener {
                    openFullscreenPreview(item)
                }
                b.root.setOnLongClickListener {
                    val next = !selectedIds.contains(item.id)
                    if (next) selectedIds.add(item.id) else selectedIds.remove(item.id)
                    b.similarPhotoCheckbox.isChecked = next
                    b.similarPhotoSelectedScrim.beVisibleIf(next)
                    updateSelectionBar()
                    true
                }
            }
        }
    }
}
