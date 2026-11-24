package com.businesscard.scanner.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.businesscard.scanner.R
import com.businesscard.scanner.data.BusinessCard
import com.businesscard.scanner.databinding.ItemBusinessCardBinding
import java.io.File

/**
 * 名刺一覧（RecyclerView）のアダプター。
 * サムネイル表示（画像があれば Glide で centerCrop、なければイニシャルアバター）、
 * 複数選択モード、重複・再スキャンバッジ表示を管理する。
 */
class BusinessCardAdapter(
    private val onItemClick: (BusinessCard) -> Unit,
    private val onLongPress: (BusinessCard) -> Unit = {},
    private val onSelectionChanged: (selectedIds: Set<Long>) -> Unit = {}
) : ListAdapter<BusinessCard, BusinessCardAdapter.ViewHolder>(DiffCallback()) {

    private val selectedIds = mutableSetOf<Long>()
    var selectionMode = false
        private set

    private var duplicateIds: Set<Long> = emptySet()

    fun updateDuplicateIds(ids: Set<Long>) {
        duplicateIds = ids
        notifyItemRangeChanged(0, itemCount)
    }

    fun startSelectionMode() {
        selectionMode = true
    }

    fun clearSelection() {
        selectionMode = false
        selectedIds.clear()
        notifyItemRangeChanged(0, itemCount)
    }

    fun getSelectedCards(): List<BusinessCard> =
        currentList.filter { it.id in selectedIds }

    inner class ViewHolder(private val binding: ItemBusinessCardBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(card: BusinessCard) {
            val context = binding.root.context

            binding.textName.text = card.personName.ifBlank {
                context.getString(R.string.fallback_unknown_name)
            }

            // 会社名と役職を1行に整理して表示
            val companyJob = listOf(card.companyName, card.jobTitle)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString(" · ")
            binding.textCompanyJob.text = companyJob.ifBlank {
                context.getString(R.string.fallback_no_company)
            }

            // 主要な連絡先（メール優先、なければ携帯/電話番号）を1行表示
            val primaryContact = when {
                card.email.isNotBlank() -> card.email.trim()
                card.mobile.isNotBlank() -> card.mobile.trim()
                card.phone.isNotBlank() -> card.phone.trim()
                else -> ""
            }
            if (primaryContact.isNotEmpty()) {
                binding.textContact.text = primaryContact
                binding.textContact.visibility = View.VISIBLE
            } else {
                binding.textContact.visibility = View.GONE
            }

            // 名刺サムネイルまたはイニシャルアバター表示
            val imageFile = resolveCardImageFile(card)
            if (imageFile != null) {
                binding.avatarText.visibility = View.GONE
                binding.imageCardThumb.visibility = View.VISIBLE
                Glide.with(binding.imageCardThumb)
                    .load(imageFile)
                    .centerCrop()
                    .into(binding.imageCardThumb)
            } else {
                Glide.with(binding.imageCardThumb).clear(binding.imageCardThumb)
                binding.imageCardThumb.visibility = View.GONE
                binding.avatarText.visibility = View.VISIBLE
                binding.avatarText.text = buildInitials(card.personName)
            }

            // 重複・再スキャンバッジ
            val isDuplicate = card.id in duplicateIds
            val needsRescan = card.personName.isBlank() &&
                (card.frontImagePath.isNotBlank() || card.backImagePath.isNotBlank())
            binding.badgeDuplicate.visibility = if (isDuplicate) View.VISIBLE else View.GONE
            binding.badgeRescan.visibility = if (needsRescan) View.VISIBLE else View.GONE
            binding.badgeRow.visibility = if (isDuplicate || needsRescan) View.VISIBLE else View.GONE

            val cardView = binding.root
            cardView.isCheckable = selectionMode
            cardView.isChecked = card.id in selectedIds

            binding.root.setOnLongClickListener {
                if (!selectionMode) {
                    onLongPress(card)
                    selectionMode = true
                    toggleSelection(card)
                }
                true
            }

            binding.root.setOnClickListener {
                if (selectionMode) {
                    toggleSelection(card)
                } else {
                    onItemClick(card)
                }
            }
        }

        private fun resolveCardImageFile(card: BusinessCard): File? {
            if (card.frontImagePath.isNotBlank()) {
                val front = File(card.frontImagePath)
                if (front.exists()) return front
            }
            if (card.backImagePath.isNotBlank()) {
                val back = File(card.backImagePath)
                if (back.exists()) return back
            }
            return null
        }

        private fun toggleSelection(card: BusinessCard) {
            if (card.id in selectedIds) selectedIds.remove(card.id)
            else selectedIds.add(card.id)
            val pos = bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) notifyItemChanged(pos)
            onSelectionChanged(selectedIds.toSet())
        }

        private fun buildInitials(name: String): String {
            val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            return when {
                parts.size >= 2 -> "${parts[0][0]}${parts[1][0]}".uppercase()
                parts.size == 1 -> parts[0][0].uppercase()
                else -> "?"
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemBusinessCardBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class DiffCallback : DiffUtil.ItemCallback<BusinessCard>() {
        override fun areItemsTheSame(oldItem: BusinessCard, newItem: BusinessCard) =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: BusinessCard, newItem: BusinessCard) =
            oldItem == newItem
    }
}
