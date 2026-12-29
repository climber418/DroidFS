package sushi.hardcore.droidfs.tools.cloud189

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import sushi.hardcore.droidfs.R
import sushi.hardcore.droidfs.databinding.ItemCloudFileBinding

/**
 * One directory of the remote drive (or the "parent" row) shown on the cloud
 * drive screen.
 */
data class CloudDriveEntry(
    val name: String,
    val relativePath: String,
    val isFolder: Boolean,
    val isParent: Boolean = false,
)

/**
 * Renders the sub-directories of the current remote folder.
 */
class CloudDriveEntryAdapter(
    private val onClick: (CloudDriveEntry) -> Unit,
) : RecyclerView.Adapter<CloudDriveEntryAdapter.Holder>() {

    private val items = mutableListOf<CloudDriveEntry>()

    fun submit(newItems: List<CloudDriveEntry>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemCloudFileBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class Holder(
        private val binding: ItemCloudFileBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: CloudDriveEntry) {
            val context = binding.root.context
            binding.textName.text = item.name
            binding.imageIcon.setImageResource(
                if (item.isParent) R.drawable.icon_back else R.drawable.icon_folder
            )
            binding.textDetail.text = when {
                item.isParent -> ""
                else -> context.getString(R.string.cloud_drive_folder)
            }
            binding.root.setOnClickListener { onClick(item) }
        }
    }
}
