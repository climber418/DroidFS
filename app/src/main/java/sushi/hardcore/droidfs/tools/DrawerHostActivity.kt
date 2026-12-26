package sushi.hardcore.droidfs.tools

import android.os.Bundle
import android.view.ViewGroup
import androidx.core.view.GravityCompat
import com.google.android.material.appbar.MaterialToolbar
import sushi.hardcore.droidfs.AppDrawer
import sushi.hardcore.droidfs.BaseActivity
import sushi.hardcore.droidfs.R
import sushi.hardcore.droidfs.Tool
import sushi.hardcore.droidfs.databinding.ActivityToolHostBinding

/**
 * Common host for every tool screen: toolbar + side drawer + content area.
 */
abstract class DrawerHostActivity : BaseActivity() {
    protected abstract val tool: Tool

    private lateinit var hostBinding: ActivityToolHostBinding

    protected val contentContainer: ViewGroup
        get() = hostBinding.contentArea

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hostBinding = ActivityToolHostBinding.inflate(layoutInflater)
        setContentView(hostBinding.root)
        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        setSupportActionBar(toolbar)
        title = getString(tool.titleRes)
        toolbar.setNavigationIcon(R.drawable.icon_menu)
        toolbar.setNavigationOnClickListener { toggleDrawer() }
        AppDrawer(this, hostBinding.drawerLayout, hostBinding.drawerContent, tool)
    }

    private fun toggleDrawer() {
        if (hostBinding.drawerLayout.isDrawerOpen(GravityCompat.START)) {
            hostBinding.drawerLayout.closeDrawer(GravityCompat.START)
        } else {
            hostBinding.drawerLayout.openDrawer(GravityCompat.START)
        }
    }
}
