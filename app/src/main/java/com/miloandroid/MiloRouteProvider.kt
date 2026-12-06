package com.miloandroid

import android.content.Context
import android.media.MediaRoute2Info
import android.media.MediaRoute2ProviderService
import android.media.MediaRouter2
import android.media.RouteDiscoveryPreference
import android.media.RoutingSessionInfo
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Milō, déclaré à Android comme un appareil de sortie distant.
 *
 * C'est ce qui fait écrire « Milō » dans la pastille de sortie du lecteur
 * (notifications, écran verrouillé) au lieu de « Ce téléphone ». Android n'y
 * prend pas un libellé fourni par l'app : il y met le nom de la session de
 * routage dont l'identifiant est celui que la session média donne à son
 * volume distant ([SESSION_ID], passé à `VolumeProviderCompat`). Une app de
 * diffusion (Cast…) fait exactement ça.
 *
 * La session de routage existe tant que la carte est ouverte, et porte le
 * volume de Milō : le curseur du sélecteur de sortie le règle aussi.
 * Android 11 et plus ; avant, la pastille n'existe pas.
 */
@RequiresApi(Build.VERSION_CODES.R)
class MiloRouteProvider : MediaRoute2ProviderService() {

    private val scope = MainScope()

    override fun onCreate() {
        super.onCreate()
        instance = this
        publish()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        scope.cancel()
        super.onDestroy()
    }

    /** Publie la route, et ouvre, met à jour ou ferme la session selon la carte. */
    private fun publish() {
        notifyRoutes(listOf(route()))
        val held = getSessionInfo(SESSION_ID)
        when {
            cardShown && held == null -> notifySessionCreated(REQUEST_ID_NONE, session())
            cardShown -> notifySessionUpdated(session())
            held != null -> notifySessionReleased(SESSION_ID)
        }
    }

    private fun route() = MediaRoute2Info.Builder(ROUTE_ID, getString(R.string.app_name))
        .addFeature(MediaRoute2Info.FEATURE_REMOTE_AUDIO_PLAYBACK)
        .setVolumeHandling(MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE)
        .setVolumeMax(VOLUME_MAX)
        .setVolume(volume)
        .setConnectionState(if (cardShown) MediaRoute2Info.CONNECTION_STATE_CONNECTED else MediaRoute2Info.CONNECTION_STATE_DISCONNECTED)
        .apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setType(MediaRoute2Info.TYPE_REMOTE_SPEAKER)
                // Milō ne reçoit pas le son des autres apps : il n'est
                // proposé comme sortie qu'à celle-ci.
                setVisibilityRestricted(setOf(packageName))
            }
        }
        .build()

    private fun session() = RoutingSessionInfo.Builder(SESSION_ID, packageName)
        .setName(getString(R.string.app_name))
        .addSelectedRoute(ROUTE_ID)
        .setVolumeHandling(MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE)
        .setVolumeMax(VOLUME_MAX)
        .setVolume(volume)
        .build()

    override fun onSetRouteVolume(requestId: Long, routeId: String, volume: Int) = setVolume(volume)

    override fun onSetSessionVolume(requestId: Long, sessionId: String, volume: Int) = setVolume(volume)

    private fun setVolume(level: Int) {
        volume = level.coerceIn(0, VOLUME_MAX)
        publish()
        scope.launch { MiloApi.setGlobalVolume(volume.toDouble() / VOLUME_MAX) }
    }

    override fun onCreateSession(requestId: Long, packageName: String, routeId: String, sessionHints: Bundle?) {
        if (packageName == this.packageName && routeId == ROUTE_ID && cardShown) {
            notifySessionCreated(requestId, session())
        } else {
            notifyRequestFailed(requestId, REASON_ROUTE_NOT_AVAILABLE)
        }
    }

    /**
     * « Arrêter la diffusion » depuis le sélecteur de sortie : Milō s'arrête,
     * comme un appareil Cast.
     *
     * La session, elle, est gardée tant que la carte reste ouverte, en pause.
     * Android ne laisse un fournisseur lié que tant qu'il tient une session
     * ou qu'une app au premier plan cherche des routes : rendue écran
     * verrouillé, la session ne pouvait plus revenir, et la pastille
     * repassait à « Ce téléphone » (constaté le 06/12/2026).
     */
    override fun onReleaseSession(requestId: Long, sessionId: String) {
        MiloPlaybackService.pause(this)
    }

    // Une seule route : rien à ajouter, retirer ou transférer.
    override fun onSelectRoute(requestId: Long, sessionId: String, routeId: String) =
        notifyRequestFailed(requestId, REASON_INVALID_COMMAND)

    override fun onDeselectRoute(requestId: Long, sessionId: String, routeId: String) =
        notifyRequestFailed(requestId, REASON_INVALID_COMMAND)

    override fun onTransferToRoute(requestId: Long, sessionId: String, routeId: String) =
        notifyRequestFailed(requestId, REASON_INVALID_COMMAND)

    companion object {
        /** L'identifiant que la session média donne à son volume distant. */
        const val SESSION_ID = "milo"
        private const val ROUTE_ID = "milo-route"
        private const val VOLUME_MAX = 100
        private const val TAG = "MiloRoute"

        private var instance: MiloRouteProvider? = null
        private var discovery: MediaRouter2.RouteCallback? = null
        private var cardShown = false
        private var volume = 0

        /**
         * Ce que le lecteur montre : appliqué tout de suite si Android tient
         * le service, à sa création sinon.
         */
        fun update(context: Context, cardShown: Boolean, volume: Int) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            if (cardShown == this.cardShown && volume == this.volume) return
            this.cardShown = cardShown
            this.volume = volume
            discover(context, cardShown)
            val provider = instance
            if (provider == null) {
                Log.i(TAG, "Pas encore lié par Android : appliqué à la liaison")
            } else {
                provider.publish()
            }
        }

        /**
         * Android ne lie un fournisseur de routes que pendant qu'une app en
         * cherche : sans recherche, la session de « Milō » n'atteint jamais
         * le système. Le lecteur en mène une, limitée à la fonction de Milō,
         * tant que sa carte est ouverte — le service au premier plan l'y
         * autorise, app fermée comprise.
         */
        @RequiresApi(Build.VERSION_CODES.R)
        private fun discover(context: Context, on: Boolean) {
            val router = MediaRouter2.getInstance(context.applicationContext)
            if (on && discovery == null) {
                val callback = object : MediaRouter2.RouteCallback() {}
                router.registerRouteCallback(
                    context.mainExecutor, callback,
                    RouteDiscoveryPreference.Builder(listOf(MediaRoute2Info.FEATURE_REMOTE_AUDIO_PLAYBACK), true).build(),
                )
                discovery = callback
            } else if (!on) {
                discovery?.let(router::unregisterRouteCallback)
                discovery = null
            }
        }
    }
}
