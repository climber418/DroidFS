package sushi.hardcore.droidfs

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.drawerlayout.widget.DrawerLayout
import sushi.hardcore.droidfs.databinding.DrawerItemBinding
import sushi.hardcore.droidfs.databinding.DrawerMainBinding
import sushi.hardcore.droidfs.tools.CloudDriveActivity
import sushi.hardcore.droidfs.tools.GridPlayerActivity
import sushi.hardcore.droidfs.tools.M3u8DownloaderActivity
import sushi.hardcore.droidfs.tools.SlimBrowserActivity
import sushi.hardcore.droidfs.tools.TinyCutActivity

/**
 * Every entry of the side drawer. GridPlayer switches between 1, 2 and 4 cells inside its screen.
 */
enum class Tool(
    val activityClass: Class<out Activity>,
    val titleRes: Int,
    val iconRes: Int,
    val accentColorRes: Int,
) {
    DROIDFS(MainActivity::class.java, R.string.tool_droidfs, R.drawable.icon_folder, R.color.green),
    SLIM_BROWSER(SlimBrowserActivity::class.java, R.string.tool_slim_browser, R.drawable.icon_browser, R.color.blue),
    DOWNLOADER(M3u8DownloaderActivity::class.java, R.string.tool_downloader, R.drawable.icon_download, R.color.orange),
    CLOUD_DRIVE(CloudDriveActivity::class.java, R.string.tool_cloud_drive, R.drawable.icon_cloud, R.color.purple),
    GRID_PLAYER(GridPlayerActivity::class.java, R.string.tool_grid_player, R.drawable.icon_view_grid, R.color.green),
    TINY_CUT(TinyCutActivity::class.java, R.string.tool_tiny_cut, R.drawable.icon_cut, R.color.blue);

    fun intent(context: Context): Intent = Intent(context, activityClass)
}

/**
 * Binds and animates the application side drawer.
 */
class AppDrawer(
    private val activity: Activity,
    private val drawerLayout: DrawerLayout,
    private val binding: DrawerMainBinding,
    private val current: Tool,
) {
    companion object {
        private const val ICON_CIRCLE_ALPHA = 0x33
    }

    private val items = mutableListOf<Pair<Tool, DrawerItemBinding>>()

    init {
        applyWindowInsets()
        addItem(binding.containerHome, Tool.DROIDFS)
        for (tool in Tool.values()) {
            if (tool != Tool.DROIDFS) {
                addItem(binding.containerTools, tool)
            }
        }
        binding.buttonCompose.setOnClickListener { navigate(Tool.SLIM_BROWSER) }
        binding.buttonSettings.setOnClickListener {
            drawerLayout.closeDrawers()
            activity.startActivity(Intent(activity, SettingsActivity::class.java))
        }
        binding.editSearch.doAfterTextChanged { filter(it?.toString().orEmpty()) }
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.drawerRoot) { view, insets ->
            view.updatePadding(top = insets.getInsets(WindowInsetsCompat.Type.systemBars()).top)
            insets
        }
    }

    private fun addItem(container: LinearLayout, tool: Tool) {
        val item = DrawerItemBinding.inflate(LayoutInflater.from(activity), container, false)
        item.textTitle.setText(tool.titleRes)
        if (tool == Tool.DROIDFS) {
            item.imageIcon.setImageResource(R.mipmap.ic_launcher)
            item.imageIcon.imageTintList = null
            item.iconContainer.background = null
            item.root.updateLayoutParams<LinearLayout.LayoutParams> {
                height = dimension(R.dimen.drawer_home_item_height)
            }
            item.imageIcon.updateLayoutParams<FrameLayout.LayoutParams> {
                width = dimension(R.dimen.drawer_home_icon_size)
                height = dimension(R.dimen.drawer_home_icon_size)
                gravity = Gravity.CENTER
            }
            item.textTitle.setTypeface(null, Typeface.BOLD)
        } else {
            val accent = ContextCompat.getColor(activity, tool.accentColorRes)
            item.imageIcon.setImageResource(tool.iconRes)
            item.imageIcon.imageTintList = ColorStateList.valueOf(accent)
            item.iconContainer.background = iconCircle(accent)
        }
        item.root.isActivated = tool == current
        item.root.setOnClickListener { navigate(tool) }
        container.addView(item.root)
        items.add(tool to item)
    }

    private fun iconCircle(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(ColorUtils.setAlphaComponent(color, ICON_CIRCLE_ALPHA))
    }

    private fun dimension(resId: Int): Int = activity.resources.getDimensionPixelSize(resId)

    private fun navigate(tool: Tool) {
        drawerLayout.closeDrawer(GravityCompat.START)
        if (tool == current) {
            return
        }
        val intent = tool.intent(activity)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        activity.startActivity(intent)
        if (current != Tool.DROIDFS) {
            // keep the back stack shallow: main screen -> current tool
            activity.finish()
        }
    }

    private fun filter(query: String) {
        val keyword = query.trim()
        var visibleTools = 0
        for ((tool, item) in items) {
            if (tool == Tool.DROIDFS) {
                item.root.isVisible = true
                continue
            }
            val visible = keyword.isEmpty() ||
                activity.getString(tool.titleRes).contains(keyword, ignoreCase = true)
            item.root.isVisible = visible
            if (visible) {
                visibleTools++
            }
        }
        binding.sectionHeader.isVisible = visibleTools > 0
    }
}
