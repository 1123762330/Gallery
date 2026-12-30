package org.fossify.gallery.activities

import android.content.Intent
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.adapters.MyRecyclerViewAdapter
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.dialogs.FilePickerDialog
import org.fossify.commons.dialogs.SecurityDialog
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getPopupMenuTheme
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.setupViewBackground
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.helpers.PROTECTION_FINGERPRINT
import org.fossify.commons.helpers.SHOW_ALL_TABS
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.interfaces.RefreshRecyclerViewListener
import org.fossify.commons.views.MyRecyclerView
import org.fossify.gallery.R
import org.fossify.gallery.databinding.ActivityManageFoldersBinding
import org.fossify.gallery.databinding.ItemManageFolderBinding
import org.fossify.gallery.extensions.addNoMedia
import org.fossify.gallery.extensions.config
import org.fossify.gallery.extensions.removeNoMedia
import org.fossify.gallery.helpers.DIRECTORY
import org.fossify.gallery.helpers.GateAuthHelper
import org.fossify.gallery.helpers.PrivateFoldersStore

class PrivateFoldersActivity : SimpleActivity(), RefreshRecyclerViewListener {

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

        if (config.isPrivateFoldersPasswordProtectionOn) {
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
        GateAuthHelper.authenticate(
            activity = this,
            title = getString(R.string.private_folders_title),
            requiredHash = config.privateFoldersPasswordHash,
            protectionType = config.privateFoldersProtectionType,
        ) { success ->
            if (success) {
                isUnlocked = true
                binding.manageFoldersHolder.beVisible()
                updateFolders()
            } else {
                finish()
            }
        }
    }

    private fun managePrivateLock() {
        if (!config.isPrivateFoldersPasswordProtectionOn) {
            SecurityDialog(this, "", SHOW_ALL_TABS) { hash, type, success ->
                if (success) {
                    config.isPrivateFoldersPasswordProtectionOn = true
                    config.privateFoldersPasswordHash = hash
                    config.privateFoldersProtectionType = type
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
            title = getString(R.string.private_folders_title),
            requiredHash = config.privateFoldersPasswordHash,
            protectionType = config.privateFoldersProtectionType,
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
                                config.isPrivateFoldersPasswordProtectionOn = true
                                config.privateFoldersPasswordHash = newHash
                                config.privateFoldersProtectionType = newType
                                val confirmMsg = if (newType == PROTECTION_FINGERPRINT) {
                                    org.fossify.commons.R.string.fingerprint_setup_successfully
                                } else {
                                    org.fossify.commons.R.string.protection_setup_successfully
                                }
                                ConfirmationDialog(this, "", confirmMsg, org.fossify.commons.R.string.ok, 0) {}
                            }
                        }
                    } else {
                        config.isPrivateFoldersPasswordProtectionOn = false
                        config.privateFoldersPasswordHash = ""
                        toast(R.string.encrypted_lock_disabled)
                    }
                }
                .setNegativeButton(org.fossify.commons.R.string.cancel, null)
                .show()
        }
    }

    private fun updateFolders() {
        if (!isUnlocked) return
        ensureBackgroundThread {
            val recovered = PrivateFoldersStore.syncAndRecover(this, deepScanIfEmpty = true)
            val folders = ArrayList(recovered.sorted())
            runOnUiThread {
                binding.manageFoldersPlaceholder.apply {
                    text = getString(R.string.private_folders_placeholder)
                    beVisibleIf(folders.isEmpty())
                    setTextColor(getProperTextColor())
                }

                val adapter = PrivateFoldersAdapter(this, folders, this, binding.manageFoldersList) { clicked ->
                    val folderPath = clicked as? String ?: return@PrivateFoldersAdapter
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
                R.id.private_lock_settings -> managePrivateLock()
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
        FilePickerDialog(this, config.lastFilepickerPath, false, config.shouldShowHidden, false, true) { path ->
            config.lastFilepickerPath = path
            ensureBackgroundThread {
                PrivateFoldersStore.markPrivate(this, path)
                addNoMedia(path) {
                    runOnUiThread {
                        updateFolders()
                    }
                }
            }
        }
    }

    private class PrivateFoldersAdapter(
        activity: BaseSimpleActivity,
        val folders: ArrayList<String>,
        val listener: RefreshRecyclerViewListener?,
        recyclerView: MyRecyclerView,
        itemClick: (Any) -> Unit,
    ) : MyRecyclerViewAdapter(activity, recyclerView, itemClick) {

        init {
            setupDragListener(true)
        }

        override fun getActionMenuId() = org.fossify.commons.R.menu.cab_remove_only

        override fun prepareActionMode(menu: Menu) {}

        override fun actionItemPressed(id: Int) {
            if (id == org.fossify.commons.R.id.cab_remove) {
                removeSelection()
            }
        }

        override fun getSelectableItemCount() = folders.size

        override fun getIsItemSelectable(position: Int) = true

        override fun getItemSelectionKey(position: Int) = folders.getOrNull(position)?.hashCode()

        override fun getItemKeyPosition(key: Int) = folders.indexOfFirst { it.hashCode() == key }

        override fun onActionModeCreated() {}

        override fun onActionModeDestroyed() {}

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            return createViewHolder(ItemManageFolderBinding.inflate(layoutInflater, parent, false).root)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val folder = folders[position]
            holder.bindView(folder, true, true) { itemView, _ ->
                setupView(itemView, folder)
            }
            bindViewHolder(holder)
        }

        override fun getItemCount() = folders.size

        private fun setupView(view: View, folder: String) {
            ItemManageFolderBinding.bind(view).apply {
                root.setupViewBackground(activity)
                manageFolderHolder.isSelected = selectedKeys.contains(folder.hashCode())
                manageFolderTitle.apply {
                    text = folder
                    setTextColor(context.getProperTextColor())
                }
                overflowMenuIcon.drawable.apply {
                    mutate()
                    setTint(activity.getProperTextColor())
                }
                overflowMenuIcon.setOnClickListener {
                    showPopupMenu(overflowMenuAnchor, folder)
                }
            }
        }

        private fun showPopupMenu(view: View, folder: String) {
            finishActMode()
            val contextTheme = ContextThemeWrapper(activity, activity.getPopupMenuTheme())
            PopupMenu(contextTheme, view, Gravity.END).apply {
                inflate(getActionMenuId())
                setOnMenuItemClickListener { item ->
                    if (item.itemId == org.fossify.commons.R.id.cab_remove) {
                        selectedKeys.clear()
                        selectedKeys.add(folder.hashCode())
                        removeSelection()
                    }
                    true
                }
                show()
            }
        }

        private fun removeSelection() {
            val selectedFolders = folders.filter { selectedKeys.contains(it.hashCode()) }
            val positions = getSelectedItemPositions()
            selectedFolders.forEach { folder ->
                PrivateFoldersStore.unmarkPrivate(activity, folder)
                activity.removeNoMedia(folder)
            }
            folders.removeAll(selectedFolders.toSet())
            removeSelectedItems(positions)
            if (folders.isEmpty()) {
                listener?.refreshItems()
            }
        }
    }
}
