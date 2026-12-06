package com.miloandroid

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * La tuile Milō des réglages rapides : ce qui joue en sous-titre, allumée
 * pendant la lecture. Un appui met en pause ou reprend, avec les commandes de
 * la source (la radio s'arrête et se relance) ; sans commande possible, il
 * ouvre l'app. Un appui long ouvre l'app aussi.
 *
 * La tuile ne lit Milō que pendant qu'elle est visible, panneau ouvert.
 */
class MiloTileService : TileService() {

    private val scope = MainScope()
    private var state: MiloAudioState? = null
    private var reachable = true
    private var refreshJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onStopListening() {
        refreshJob?.cancel()
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val state = state
        val command = state?.toggleCommand
        if (state == null || command == null) {
            openApp()
            return
        }
        // Le geste s'affiche tout de suite ; Milō confirme à la relecture.
        qsTile?.apply {
            this.state = if (state.isPlaying) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            updateTile()
        }
        scope.launch {
            MiloApi.control(state.source, command)
            // Le temps que la source applique : une relecture immédiate verrait l'ancien état.
            delay(800)
            refresh()
        }
    }

    private fun refresh() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            val read = MiloApi.audioState()
            reachable = read != null
            state = read
            render()
        }
    }

    private fun render() {
        val tile = qsTile ?: return
        val state = state
        tile.label = getString(R.string.app_name)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_milo)
        tile.state = if (state?.isPlaying == true) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE

        val subtitle = when {
            !reachable || state == null -> getString(R.string.tile_unavailable)
            state.source == "none" -> getString(R.string.tile_nothing_playing)
            else -> {
                val shown = state.shown { getString(R.string.cd_untitled_track, it) } ?: MiloSourceCard.card(state)
                listOfNotNull(shown.title, shown.artist).joinToString(" · ")
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = subtitle
        tile.contentDescription = "${tile.label}, $subtitle"
        tile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
