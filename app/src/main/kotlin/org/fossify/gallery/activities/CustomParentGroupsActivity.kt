package org.fossify.gallery.activities

import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import org.fossify.commons.dialogs.FilePickerDialog
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.internalStoragePath
import org.fossify.commons.extensions.sdCardPath
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.gallery.R
import org.fossify.gallery.databinding.ActivityManageFoldersBinding
import org.fossify.gallery.databinding.ItemCustomParentGroupBinding
import org.fossify.gallery.extensions.config
import org.fossify.gallery.extensions.getCachedDirectories
import org.fossify.gallery.extensions.getFolderNameFromPath
import org.fossify.gallery.models.Directory
import java.io.File
import java.util.Locale

class CustomParentGroupsActivity : SimpleActivity() {

    private val binding by viewBinding(ActivityManageFoldersBinding::inflate)
    private val candidates = ArrayList<CandidateParent>()
    private lateinit var candidateAdapter: CandidateParentAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        setupOptionsMenu()
        binding.manageFoldersToolbar.title = getString(R.string.custom_parent_groups_title)

        setupEdgeToEdge(
            padTopSystem = listOf(binding.manageFoldersAppbar),
            padBottomSystem = listOf(binding.manageFoldersList)
        )
        setupMaterialScrollListener(binding.manageFoldersList, binding.manageFoldersAppbar)

        candidateAdapter = CandidateParentAdapter()
        binding.manageFoldersList.adapter = candidateAdapter
        loadCandidates()
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.manageFoldersAppbar, NavigationIcon.Arrow)
    }

    private fun setupOptionsMenu() {
        binding.manageFoldersToolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.add_folder -> addFolderManually()
                else -> return@setOnMenuItemClickListener false
            }
            return@setOnMenuItemClickListener true
        }
    }

    private fun addFolderManually() {
        FilePickerDialog(this, config.lastFilepickerPath, false, config.shouldShowHidden, false, true) {
            config.lastFilepickerPath = it
            config.addCustomParentGroupFolder(it)
            loadCandidates()
        }
    }

    private fun loadCandidates() {
        getCachedDirectories(false, false) { dirs ->
            val built = buildCandidateList(dirs)
            runOnUiThread {
                candidates.clear()
                candidates.addAll(built)
                candidateAdapter.notifyDataSetChanged()
                updateToolbarSubtitle()
                binding.manageFoldersPlaceholder.apply {
                    text = getString(R.string.custom_parent_groups_placeholder)
                    beVisibleIf(candidates.isEmpty())
                    setTextColor(getProperTextColor())
                }
            }
        }
    }

    private fun updateToolbarSubtitle() {
        val selectedCount = config.customParentGroupFolders.size
        binding.manageFoldersToolbar.title = if (selectedCount > 0) {
            getString(R.string.custom_parent_groups_title_count, selectedCount)
        } else {
            getString(R.string.custom_parent_groups_title)
        }
    }

    private fun buildCandidateList(dirs: ArrayList<Directory>): List<CandidateParent> {
        val intRoot = internalStoragePath.trimEnd('/')
        val sdRoot = sdCardPath.trimEnd('/')
        val stopRoots = setOf(intRoot, sdRoot, "", "/storage", "/storage/emulated").map { it.lowercase(Locale.ROOT) }.toSet()

        val selectedSet = config.customParentGroupFolders.map { it.trimEnd('/') }.toHashSet()
        val childrenByParent = LinkedHashMap<String, LinkedHashSet<String>>()
        val sizeByParent = LinkedHashMap<String, Long>()

        val validDirs = dirs.filter { !it.areFavorites() && !it.isRecycleBin() && !config.isPrivateFolder(it.path) }
        for (dir in validDirs) {
            val cleanDirPath = dir.path.trimEnd('/')
            val effectiveSize = if (dir.size > 0L) {
                dir.size
            } else {
                File(cleanDirPath).listFiles()?.sumOf { if (it.isFile && !it.name.startsWith('.')) it.length() else 0L } ?: 0L
            }
            var cursor = File(cleanDirPath).parentFile
            while (cursor != null) {
                val p = cursor.absolutePath.trimEnd('/')
                if (stopRoots.contains(p.lowercase(Locale.ROOT))) break
                childrenByParent.getOrPut(p) { LinkedHashSet() }.add(dir.name)
                sizeByParent[p] = (sizeByParent[p] ?: 0L) + effectiveSize
                cursor = cursor.parentFile
            }
        }

        // Ensure all already-selected custom parents are always shown even if empty or manually picked
        for (sel in selectedSet) {
            childrenByParent.putIfAbsent(sel, LinkedHashSet())
        }

        return childrenByParent.entries
            .filter { (path, subAlbums) ->
                selectedSet.any { it.equals(path, ignoreCase = true) } || subAlbums.size >= 2
            }
            .map { (path, subAlbums) ->
                val isChecked = selectedSet.any { it.equals(path, ignoreCase = true) }
                CandidateParent(
                    path = path,
                    displayName = getFolderNameFromPath(path),
                    displayPath = toShortRelativePath(path, intRoot, sdRoot),
                    childAlbumNames = subAlbums.toList().sortedBy { it.lowercase(Locale.getDefault()) },
                    totalSizeBytes = sizeByParent[path] ?: 0L,
                    isSelected = isChecked,
                )
            }
            .sortedWith(
                compareByDescending<CandidateParent> { it.isSelected }
                    .thenByDescending { it.childAlbumNames.size }
                    .thenBy { it.displayPath.lowercase(Locale.getDefault()) }
            )
    }

    private fun toShortRelativePath(absPath: String, intRoot: String, sdRoot: String): String {
        if (intRoot.isNotEmpty() && absPath.startsWith("$intRoot/", ignoreCase = true)) {
            return absPath.substring(intRoot.length + 1)
        }
        if (sdRoot.isNotEmpty() && absPath.startsWith("$sdRoot/", ignoreCase = true)) {
            return "SD/${absPath.substring(sdRoot.length + 1)}"
        }
        return absPath
    }

    private data class CandidateParent(
        val path: String,
        val displayName: String,
        val displayPath: String,
        val childAlbumNames: List<String>,
        val totalSizeBytes: Long,
        var isSelected: Boolean,
    )

    private inner class CandidateParentAdapter : RecyclerView.Adapter<CandidateParentAdapter.Holder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val itemBinding = ItemCustomParentGroupBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(itemBinding)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(candidates[position])
        }

        override fun getItemCount(): Int = candidates.size

        inner class Holder(private val b: ItemCustomParentGroupBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: CandidateParent) {
                val textColor = getProperTextColor()
                val primaryColor = getProperPrimaryColor()
                b.customParentName.setTextColor(textColor)
                b.customParentPath.setTextColor(textColor)
                b.customParentPreview.setTextColor(textColor)
                b.customParentCount.setTextColor(if (item.isSelected) primaryColor else textColor)

                b.customParentCheckbox.isChecked = item.isSelected
                b.customParentName.text = item.displayName
                b.customParentPath.text = item.displayPath
                b.customParentCount.text = if (item.totalSizeBytes > 0L) {
                    val sizeStr = Formatter.formatShortFileSize(this@CustomParentGroupsActivity, item.totalSizeBytes)
                    getString(R.string.parent_group_album_count_size, item.childAlbumNames.size, sizeStr)
                } else {
                    getString(R.string.custom_parent_subalbum_count, item.childAlbumNames.size)
                }

                val previewText = if (item.childAlbumNames.isNotEmpty()) {
                    val joined = item.childAlbumNames.take(6).joinToString("、")
                    val suffix = if (item.childAlbumNames.size > 6) "…" else ""
                    getString(R.string.custom_parent_preview_format, "$joined$suffix")
                } else {
                    getString(R.string.custom_parent_preview_empty)
                }
                b.customParentPreview.text = previewText

                b.root.setOnClickListener {
                    val next = !item.isSelected
                    item.isSelected = next
                    if (next) {
                        config.addCustomParentGroupFolder(item.path)
                    } else {
                        config.removeCustomParentGroupFolder(item.path)
                    }
                    b.customParentCheckbox.isChecked = next
                    b.customParentCount.setTextColor(if (next) primaryColor else textColor)
                    updateToolbarSubtitle()
                }
            }
        }
    }
}
