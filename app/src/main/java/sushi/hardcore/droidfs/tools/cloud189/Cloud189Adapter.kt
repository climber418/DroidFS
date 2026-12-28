package sushi.hardcore.droidfs.tools.cloud189

import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import sushi.hardcore.droidfs.R
import sushi.hardcore.droidfs.databinding.ItemCloudFileBinding

/**
 * Renders the children of one 189 cloud drive folder.
 */
class Cloud189Adapter(
    private val onClick: (Cloud189Item) -> Unit,
) : RecyclerView.Adapter<Cloud189Adapter.Holder>() {
    companion object {
        private val VIDEO_EXTENSIONS =
            setOf("mp4", "mkv", "avi", "mov", "webm", "ts", "m4v", "flv", "3gp")
        private val IMAGE_EXTENSIONS =
            setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "avif")
        private val AUDIO_EXTENSIONS =
            setOf("mp3", "flac", "wav", "aac", "ogg", "m4a", "opus")
        private val TEXT_EXTENSIONS = setOf(
            "txt", "md", "log", "json", "xml", "html", "htm", "csv",
            "kt", "java", "py", "js", "css",
        )
    }

    private val items = mutableListOf<Cloud189Item>()

    fun submit(newItems: List<Cloud189Item>) {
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
        fun bind(item: Cloud189Item) {
            val context = binding.root.context
            binding.textName.text = item.name
            binding.imageIcon.setImageResource(iconOf(item))
            binding.textDetail.text = when {
                item.isParent -> ""
                item.isFolder -> context.getString(R.string.cloud_drive_folder)
                else -> {
                    val size = Formatter.formatShortFileSize(context, item.size)
                    if (item.modified.isEmpty()) size else "$size · ${item.modified}"
                }
            }
            binding.root.setOnClickListener { onClick(item) }
        }
    }

    private fun iconOf(item: Cloud189Item): Int {
        if (item.isParent) {
            return R.drawable.icon_back
        }
        if (item.isFolder) {
            return R.drawable.icon_folder
        }
        val extension = item.name.substringAfterLast('.', "").lowercase()
        return when (extension) {
            in VIDEO_EXTENSIONS -> R.drawable.icon_file_video
            in IMAGE_EXTENSIONS -> R.drawable.icon_file_image
            in AUDIO_EXTENSIONS -> R.drawable.icon_file_audio
            in TEXT_EXTENSIONS -> R.drawable.icon_file_text
            "pdf" -> R.drawable.icon_file_pdf
            else -> R.drawable.icon_file_unknown
        }
    }
}
