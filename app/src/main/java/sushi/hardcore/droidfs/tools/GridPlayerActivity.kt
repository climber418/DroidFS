package sushi.hardcore.droidfs.tools

import android.net.Uri
import android.os.Bundle
import android.widget.GridLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import sushi.hardcore.droidfs.R
import sushi.hardcore.droidfs.Tool
import sushi.hardcore.droidfs.databinding.ActivityGridPlayerBinding
import sushi.hardcore.droidfs.databinding.GridCellBinding

/**
 * Plays one video per screen, switching between a 1, 2 or 4 cells grid from the toolbar buttons.
 */
class GridPlayerActivity : DrawerHostActivity() {
    companion object {
        private const val ONE_CELL = 1
        private const val TWO_CELLS = 2
        private const val FOUR_CELLS = 4
        private const val COLUMNS_FOR_FOUR_CELLS = 2
        private const val ROWS_FOR_MULTI_CELLS = 2
        private const val CELL_WEIGHT = 1f
    }

    override val tool = Tool.GRID_PLAYER

    private lateinit var binding: ActivityGridPlayerBinding
    private val cells = mutableListOf<GridCellBinding>()
    private val players = mutableListOf<ExoPlayer?>()
    private var cellsCount = ONE_CELL
    private var pendingCell = 0

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            play(pendingCell, uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGridPlayerBinding.inflate(layoutInflater, contentContainer, true)
        binding.buttonPick.setOnClickListener { pickIntoFirstEmptyCell() }
        binding.buttonClear.setOnClickListener { buildGrid() }
        binding.toggleGrid.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) {
                return@addOnButtonCheckedListener
            }
            val newCount = when (checkedId) {
                R.id.button_grid_2 -> TWO_CELLS
                R.id.button_grid_4 -> FOUR_CELLS
                else -> ONE_CELL
            }
            if (newCount != cellsCount) {
                cellsCount = newCount
                buildGrid(preserveVideos = true)
            }
        }
        buildGrid()
    }

    private fun buildGrid(preserveVideos: Boolean = false) {
        val previousUris = if (preserveVideos) {
            players.map { it?.currentMediaItem?.localConfiguration?.uri }
        } else {
            emptyList()
        }
        releasePlayers()
        binding.grid.removeAllViews()
        cells.clear()
        val columns = if (cellsCount == FOUR_CELLS) COLUMNS_FOR_FOUR_CELLS else ONE_CELL
        val rows = if (cellsCount == ONE_CELL) ONE_CELL else ROWS_FOR_MULTI_CELLS
        binding.grid.columnCount = columns
        binding.grid.rowCount = rows
        repeat(cellsCount) { index ->
            val cell = GridCellBinding.inflate(layoutInflater, binding.grid, false)
            cell.root.setOnClickListener { onCellClick(index) }
            val params = GridLayout.LayoutParams(
                GridLayout.spec(index / columns, CELL_WEIGHT),
                GridLayout.spec(index % columns, CELL_WEIGHT),
            ).apply {
                width = 0
                height = 0
            }
            binding.grid.addView(cell.root, params)
            cells.add(cell)
            players.add(null)
            val uri = previousUris.getOrNull(index)
            if (uri != null) {
                play(index, uri)
            }
        }
    }

    private fun onCellClick(index: Int) {
        val player = players[index]
        if (player == null) {
            pendingCell = index
            pickVideo.launch(arrayOf("video/*"))
        } else if (player.isPlaying) {
            player.pause()
        } else {
            player.play()
        }
    }

    private fun pickIntoFirstEmptyCell() {
        val index = players.indexOfFirst { it == null }
        if (index < 0) {
            Toast.makeText(this, R.string.grid_player_all_busy, Toast.LENGTH_SHORT).show()
            return
        }
        pendingCell = index
        pickVideo.launch(arrayOf("video/*"))
    }

    private fun play(index: Int, uri: Uri) {
        val player = players[index]
            ?: ExoPlayer.Builder(this).build().also { players[index] = it }
        val cell = cells[index]
        cell.playerView.player = player
        cell.textHint.isVisible = false
        player.setMediaItem(MediaItem.fromUri(uri))
        player.prepare()
        player.playWhenReady = true
    }

    private fun releasePlayers() {
        cells.forEach { it.playerView.player = null }
        players.forEach { it?.release() }
        players.clear()
    }

    override fun onStop() {
        super.onStop()
        players.forEach { it?.pause() }
    }

    override fun onDestroy() {
        super.onDestroy()
        releasePlayers()
    }
}
