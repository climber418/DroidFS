package sushi.hardcore.droidfs.tools

import android.os.Bundle
import sushi.hardcore.droidfs.Tool
import sushi.hardcore.droidfs.databinding.ActivityCloudDriveBinding

/**
 * Placeholder screen for the China Telecom 189 cloud drive.
 */
class CloudDriveActivity : DrawerHostActivity() {
    override val tool = Tool.CLOUD_DRIVE

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ActivityCloudDriveBinding.inflate(layoutInflater, contentContainer, true)
    }
}
