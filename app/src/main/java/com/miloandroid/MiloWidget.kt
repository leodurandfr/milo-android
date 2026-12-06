package com.miloandroid

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Le widget de l'écran d'accueil, celui de Milo-iOS : le logo de Milō
 * au-dessus de deux boutons − et +. Un appui règle le volume d'un cran de
 * l'interface et montre le niveau trois secondes, puis le logo revient. Le
 * logo s'atténue quand Milō ne répond pas, ou qu'aucun appareil ne passe son
 * volume par lui.
 */
class MiloWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        MiloWidget.scope.launch {
            try {
                MiloWidget.refresh(context)
            } finally {
                pending.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val direction = when (intent.action) {
            MiloWidget.ACTION_VOLUME_UP -> 1
            MiloWidget.ACTION_VOLUME_DOWN -> -1
            else -> return super.onReceive(context, intent)
        }
        // Rendu dès le cran envoyé : Android livre les appuis un à un, et
        // garder la main pendant les trois secondes du niveau à l'écran
        // retenait d'autant chaque appui suivant (constaté le 06/12/2026 :
        // trois appuis rapides, un cran toutes les trois secondes).
        val pending = goAsync()
        MiloWidget.scope.launch {
            try {
                MiloWidget.tap(context, direction)
            } finally {
                pending.finish()
            }
        }
    }
}

object MiloWidget {

    const val ACTION_VOLUME_UP = "com.miloandroid.widget.VOLUME_UP"
    const val ACTION_VOLUME_DOWN = "com.miloandroid.widget.VOLUME_DOWN"

    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private const val PREFS = "milo_widget"
    private const val KEY_VOLUME = "volume_db"
    private const val KEY_READY = "ready"
    private const val KEY_MUTED = "muted"
    private const val KEY_INTERACTION = "interaction_at"

    /** Le niveau reste affiché trois secondes après le dernier appui, comme sur iOS. */
    private const val SHOW_VOLUME_MS = 3_000L

    /** Au-delà de cinq secondes sans appui, une rafale nouvelle relit le volume réel avant d'afficher. */
    private const val BURST_GAP_MS = 5_000L

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Relit Milō et redessine le logo, atténué ou non. */
    suspend fun refresh(context: Context) {
        store(context, MiloApi.volumeState())
        render(context, showVolume = false)
    }

    /**
     * L'app sait déjà si Milō répond : elle ne fait redessiner que si ça change,
     * sans requête de plus. Appelée à chaque sondage de l'app.
     */
    fun noteReachable(context: Context, reachable: Boolean) {
        if (!hasWidgets(context)) return
        if (reachable) {
            // Joignable ne dit pas pilotable : on relit le volume, une fois.
            if (!prefs(context).getBoolean(KEY_READY, false)) scope.launch { refresh(context) }
        } else if (prefs(context).getBoolean(KEY_READY, true)) {
            prefs(context).edit().putBoolean(KEY_READY, false).apply()
            render(context, showVolume = false)
        }
    }

    suspend fun tap(context: Context, direction: Int) {
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        val lastTap = prefs.getLong(KEY_INTERACTION, 0)
        prefs.edit().putLong(KEY_INTERACTION, now).apply()

        // Une rafale qui commence relit le volume réel et le pas : sinon on
        // partirait d'un niveau en cache périmé, et du pas de repli.
        if (now - lastTap > BURST_GAP_MS) {
            val settings = scope.async { MiloApi.syncVolumeStep(context) }
            store(context, MiloApi.volumeState())
            settings.await()
        }
        if (!prefs.getBoolean(KEY_READY, false)) {
            render(context, showVolume = false)
            return
        }

        // Le niveau visé s'affiche tout de suite ; celui que Milō confirme le remplace.
        val optimistic = prefs.getFloat(KEY_VOLUME, -20f) + direction * MiloApi.volumeStep(context)
        prefs.edit().putFloat(KEY_VOLUME, optimistic.toFloat()).putBoolean(KEY_MUTED, false).apply()
        render(context, showVolume = true)

        MiloVolume.step(context, direction)
        MiloVolume.awaitIdle()
        val applied = MiloVolume.lastApplied
        if (applied != null) {
            prefs.edit().putFloat(KEY_VOLUME, applied.toFloat()).apply()
        } else {
            // Refusé ou sans réponse : on relit, plutôt que d'afficher un niveau inventé.
            store(context, MiloApi.volumeState())
        }
        render(context, showVolume = prefs.getBoolean(KEY_READY, false))

        // Le logo revient trois secondes après le **dernier** appui, hors du
        // délai de l'appui : le processus survit d'ordinaire bien plus longtemps.
        scope.launch {
            delay(SHOW_VOLUME_MS)
            if (prefs.getLong(KEY_INTERACTION, 0) == now) render(context, showVolume = false)
        }
    }

    private fun store(context: Context, state: MiloApi.VolumeState?) {
        val edit = prefs(context).edit()
        if (state == null) {
            edit.putBoolean(KEY_READY, false)
        } else {
            edit.putBoolean(KEY_READY, state.canControl)
                .putFloat(KEY_VOLUME, state.volumeDb.toFloat())
                .putBoolean(KEY_MUTED, state.muted)
        }
        edit.apply()
    }

    private fun hasWidgets(context: Context) = widgetIds(context).isNotEmpty()

    private fun widgetIds(context: Context): IntArray =
        AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, MiloWidgetProvider::class.java))

    private fun render(context: Context, showVolume: Boolean) {
        val prefs = prefs(context)
        val views = RemoteViews(context.packageName, R.layout.widget_milo)

        // `global_mute`, et non « au plancher » : les crans s'arrêtent justement
        // au plancher, qui afficherait « muet » alors que le son passe.
        val text = if (prefs.getBoolean(KEY_MUTED, false)) {
            context.getString(R.string.muted)
        } else {
            "${prefs.getFloat(KEY_VOLUME, -20f).toInt()} dB"
        }
        views.setTextViewText(R.id.widget_volume, text)
        views.setViewVisibility(R.id.widget_volume, if (showVolume) View.VISIBLE else View.GONE)
        views.setViewVisibility(R.id.widget_logo, if (showVolume) View.GONE else View.VISIBLE)
        // Atténué tant qu'on ne peut pas réellement agir sur le volume.
        views.setInt(R.id.widget_logo, "setImageAlpha", if (prefs.getBoolean(KEY_READY, false)) 255 else 77)

        views.setOnClickPendingIntent(R.id.widget_minus, tapIntent(context, ACTION_VOLUME_DOWN))
        views.setOnClickPendingIntent(R.id.widget_plus, tapIntent(context, ACTION_VOLUME_UP))
        views.setOnClickPendingIntent(android.R.id.background, openAppIntent(context))

        AppWidgetManager.getInstance(context).updateAppWidget(widgetIds(context), views)
    }

    private fun tapIntent(context: Context, action: String) = PendingIntent.getBroadcast(
        context, action.hashCode(),
        Intent(context, MiloWidgetProvider::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openAppIntent(context: Context) = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}
