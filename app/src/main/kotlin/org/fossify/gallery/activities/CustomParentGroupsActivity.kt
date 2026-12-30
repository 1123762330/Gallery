package org.fossify.gallery.activities

import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.PopupMenu
import org.fossify.commons.activities.BaseSimpleActivity
import org.fossify.commons.adapters.MyRecyclerViewAdapter
import org.fossify.commons.dialogs.FilePickerDialog
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getPopupMenuTheme
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.setupViewBackground
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.interfaces.RefreshRecyclerViewListener
import org.fossify.commons.views.MyRecyclerView
import org.fossify.gallery.R
import org.fossify.gallery.databinding.ActivityManageFoldersBinding
import org.fossify.gallery.databinding.ItemManageFolderBinding
import org.fossify.gallery.extensions.config

class CustomParentGroupsActivity : SimpleActivity(), RefreshRecyclerViewListener {

    private val binding by viewBinding(ActivityManageFoldersBinding::inflate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        updateFolders()
        setupOptionsMenu()
        binding.manageFoldersToolbar.title = getString(R.string.custom_parent_groups_title)

        setupEdgeToEdge(
            padTopSystem = listOf(binding.manageFoldersAppbar),
            padBottomSystem = listOf(binding.manageFoldersList)
        )
        setupMaterialScrollListener(binding.manageFoldersList, binding.manageFoldersAppbar)
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.manageFoldersAppbar, NavigationIcon.Arrow)
    }

    private fun updateFolders() {
        val folders = ArrayList(config.customParentGroupFolders.sorted())
        binding.manageFoldersPlaceholder.apply {
            text = getString(R.string.custom_parent_groups_placeholder)
            beVisibleIf(folders.isEmpty())
            setTextColor(getProperTextColor())
        }

        val adapter = CustomParentFoldersAdapter(this, folders, this, binding.manageFoldersList) {}
        binding.manageFoldersList.adapter = adapter
    }

    private fun setupOptionsMenu() {
        binding.manageFoldersToolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.add_folder -> addFolder()
                else -> return@setOnMenuItemClickListener false
            }
            return@setOnMenuItemClickListener true
        }
    }

    override fun refreshItems() {
        updateFolders()
    }

    private fun addFolder() {
        FilePickerDialog(this, config.lastFilepickerPath, false, config.shouldShowHidden, false, true) {
            config.lastFilepickerPath = it
            config.addCustomParentGroupFolder(it)
            updateFolders()
        }
    }

    private class CustomParentFoldersAdapter(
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
            selectedFolders.forEach { activity.config.removeCustomParentGroupFolder(it) }
            folders.removeAll(selectedFolders.toSet())
            removeSelectedItems(positions)
            if (folders.isEmpty()) {
                listener?.refreshItems()
            }
        }
    }
}
