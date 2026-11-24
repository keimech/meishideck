package com.businesscard.scanner.ui

import android.content.Intent
import android.os.Bundle
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.businesscard.scanner.App
import com.businesscard.scanner.R
import com.businesscard.scanner.data.BusinessCard
import com.businesscard.scanner.databinding.ActivityMainBinding
import com.businesscard.scanner.util.BackupManager
import com.google.android.material.chip.Chip
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: BusinessCardViewModel by viewModels()
    private lateinit var adapter: BusinessCardAdapter
    private var actionMode: ActionMode? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val crashFile = (application as App).crashFile()
        if (crashFile.exists()) {
            lifecycleScope.launch {
                val msg = withContext(Dispatchers.IO) {
                    crashFile.readText().take(4096).also { crashFile.delete() }
                }
                val tv = android.widget.TextView(this@MainActivity).apply {
                    text = "CRASH LOG\n\n$msg"
                    setPadding(24, 24, 24, 24)
                    textSize = 10f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTextIsSelectable(true)
                }
                val scroll = android.widget.ScrollView(this@MainActivity).apply { addView(tv) }
                setContentView(scroll)
            }
            return
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)

        adapter = BusinessCardAdapter(
            onItemClick = { card ->
                val intent = Intent(this, ContactDetailActivity::class.java)
                intent.putExtra(ContactDetailActivity.EXTRA_CARD_ID, card.id)
                startActivity(intent)
            },
            onLongPress = { startBatchMode() },
            onSelectionChanged = { ids ->
                actionMode?.title = getString(R.string.n_selected, ids.size)
                if (ids.isEmpty() && adapter.selectionMode) {
                    actionMode?.finish()
                }
            }
        )

        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter

        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
            override fun onMove(
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
                t: RecyclerView.ViewHolder
            ) = false

            override fun getSwipeDirs(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int =
                if (adapter.selectionMode) 0 else super.getSwipeDirs(rv, vh)

            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                val pos = vh.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return
                val card = adapter.currentList.getOrNull(pos) ?: return
                // Undo 期間中はレコードと対応履歴を保持し、Snackbar 終了後に実削除する
                adapter.notifyItemChanged(pos)
                Snackbar.make(
                    binding.root,
                    getString(
                        R.string.contact_deleted,
                        card.personName.ifBlank { getString(R.string.fallback_unknown_name) }
                    ),
                    Snackbar.LENGTH_LONG
                )
                    .setAction(R.string.undo) { }
                    .addCallback(object : Snackbar.Callback() {
                        override fun onDismissed(snackbar: Snackbar, event: Int) {
                            if (event != Snackbar.Callback.DISMISS_EVENT_ACTION) {
                                viewModel.delete(card)
                            }
                        }
                    })
                    .show()
            }
        }).attachToRecyclerView(binding.recyclerView)

        viewModel.displayCards.observe(this) { cards ->
            adapter.submitList(cards)
            binding.emptyView.visibility = if (cards.isEmpty()) View.VISIBLE else View.GONE
        }

        viewModel.duplicateIds.observe(this) { ids ->
            adapter.updateDuplicateIds(ids)
        }

        viewModel.allCards.observe(this) {
            refreshTagFilter()
        }

        val openScanner: (View) -> Unit = {
            startActivity(Intent(this, ScanActivity::class.java))
        }
        binding.fab.setOnClickListener(openScanner)
        binding.btnScanFirst.setOnClickListener(openScanner)

        // 常設検索バーの入力監視とクリア制御
        binding.searchEditText.addTextChangedListener { text ->
            val query = text?.toString().orEmpty()
            binding.btnClearSearch.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
            viewModel.setSearchQuery(query)
        }

        binding.btnClearSearch.setOnClickListener {
            binding.searchEditText.text?.clear()
            binding.searchEditText.clearFocus()
            hideKeyboard()
        }

        binding.searchEditText.setOnEditorActionListener { _, _, _ ->
            hideKeyboard()
            binding.searchEditText.clearFocus()
            true
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(binding.searchEditText.windowToken, 0)
    }

    private fun startBatchMode() {
        if (actionMode != null) return
        actionMode = startActionMode(object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                mode.menuInflater.inflate(R.menu.menu_batch, menu)
                mode.title = getString(R.string.n_selected, 0)
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                return when (item.itemId) {
                    R.id.batch_export_csv -> {
                        exportSelectedCsv(adapter.getSelectedCards())
                        mode.finish()
                        true
                    }
                    R.id.batch_delete -> {
                        val cards = adapter.getSelectedCards()
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(getString(R.string.batch_delete_title, cards.size))
                            .setMessage(R.string.batch_delete_message)
                            .setPositiveButton(R.string.delete) { _, _ ->
                                cards.forEach { viewModel.delete(it) }
                                mode.finish()
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                        true
                    }
                    else -> false
                }
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                adapter.clearSelection()
                actionMode = null
            }
        })
    }

    private fun exportSelectedCsv(cards: List<BusinessCard>) {
        if (cards.isEmpty()) {
            Toast.makeText(this, getString(R.string.nothing_selected), Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val file = BackupManager.createCsvFile(this@MainActivity, cards)
            BackupManager.shareFile(
                context = this@MainActivity,
                file = file,
                mimeType = "text/csv",
                subject = getString(R.string.export_csv_selected_subject, cards.size),
                chooserTitle = getString(R.string.export_via_chooser)
            )
        }
    }

    private fun refreshTagFilter() {
        lifecycleScope.launch {
            val tags = viewModel.getAllTags()
            if (tags.isEmpty()) {
                binding.tagFilterScroll.visibility = View.GONE
                return@launch
            }
            binding.tagFilterScroll.visibility = View.VISIBLE
            val activeTag = viewModel.getTagFilter()
            val chipGroup = binding.chipGroupFilter
            chipGroup.removeAllViews()
            tags.forEach { tag ->
                val chip = Chip(this@MainActivity).apply {
                    text = tag
                    isCheckable = true
                    isChecked = (tag == activeTag)
                    setOnCheckedChangeListener { _, isChecked ->
                        if (isChecked) viewModel.setTagFilter(tag)
                        else viewModel.setTagFilter("")
                    }
                }
                chipGroup.addView(chip)
            }
        }
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val checked = when (viewModel.getSortOrder()) {
            SortOrder.NAME_ASC -> R.id.sort_name
            SortOrder.COMPANY_ASC -> R.id.sort_company
            SortOrder.DATE_NEWEST -> R.id.sort_newest
            SortOrder.DATE_OLDEST -> R.id.sort_oldest
        }
        menu.findItem(checked)?.isChecked = true
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        val sortOrder = when (item.itemId) {
            R.id.sort_name -> SortOrder.NAME_ASC
            R.id.sort_company -> SortOrder.COMPANY_ASC
            R.id.sort_newest -> SortOrder.DATE_NEWEST
            R.id.sort_oldest -> SortOrder.DATE_OLDEST
            else -> null
        }
        if (sortOrder != null) {
            viewModel.setSortOrder(sortOrder)
            item.isChecked = true
            return true
        }
        return when (item.itemId) {
            R.id.action_my_card -> {
                startActivity(Intent(this, MyCardActivity::class.java))
                true
            }
            R.id.action_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }
}
