package com.miloandroid

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.IBinder
import android.os.SystemClock
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.media.VolumeProviderCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Le lecteur de l'écran verrouillé : une session média qui montre ce que joue
 * Milō, en commande la lecture, et donne aux boutons de volume du téléphone le
 * volume de Milō, écran verrouillé compris.
 *
 * **Le WebSocket de Milō plutôt qu'un sondage.** Milō pousse son état
 * (`source/state`), les sauts de sa tête de lecture (`source/position`) et son
 * volume (`volume/volume_changed`) à chaque changement, et seulement alors :
 * la carte suit à l'instant, sans réveiller le téléphone toutes les deux
 * secondes pour rien.
 *
 * **Le cycle de vie suit celui de la carte iOS**, que Milō décide par ses
 * push : une carte s'ouvre sur une lecture, se ferme aussitôt sans source et
 * cinq minutes après la fin de la lecture sinon. Android n'ayant pas ces push,
 * le service applique la même règle lui-même.
 *
 * **Une carte ne s'ouvre que l'app au premier plan.** Android refuse de
 * passer un service au premier plan depuis l'arrière-plan : le service tourne
 * avec l'app, s'arrête avec elle s'il n'a pas de carte, et garde sa carte au
 * premier plan, en pause comprise, jusqu'à ce qu'elle se ferme. Une lecture
 * lancée ailleurs pendant que l'app est fermée n'a donc pas de carte avant le
 * prochain passage dans l'app.
 */
class MiloPlaybackService : Service() {

    private val scope = MainScope()
    private lateinit var session: MediaSessionCompat
    private lateinit var volumeProvider: VolumeProviderCompat

    private var state: MiloAudioState? = null

    /** Horloge du téléphone moins celle de Milō, en secondes : l'ancrage de position est daté par Milō. */
    private var serverClockOffset = 0.0

    /** La carte est montrée, et le service au premier plan. */
    private var cardShown = false

    /** Dernière fois que Milō jouait, horloge `elapsedRealtime`. */
    private var lastPlayingAt = 0L
    private var idleJob: Job? = null

    private var socket: WebSocket? = null
    private var reconnectAttempts = 0
    private var reconnectJob: Job? = null
    private var unreachableJob: Job? = null

    private var artworkPath: String? = null
    private var artwork: Bitmap? = null
    private var artworkJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(getString(R.string.playback_channel_name))
                .setShowBadge(false)
                .build()
        )

        // L'identifiant du volume est celui de la session de routage de
        // `MiloRouteProvider` : c'est ce lien qui fait écrire « Milō » dans
        // la pastille de sortie du lecteur.
        volumeProvider = object : VolumeProviderCompat(
            VOLUME_CONTROL_ABSOLUTE, VOLUME_MAX, VOLUME_MAX / 2, MiloRouteProvider.SESSION_ID,
        ) {
            override fun onSetVolumeTo(volume: Int) {
                currentVolume = volume
                syncRoute()
                scope.launch { MiloApi.setGlobalVolume(volume.toDouble() / VOLUME_MAX) }
            }

            override fun onAdjustVolume(direction: Int) {
                // Seuls les crans ; `0` ne fait qu'afficher le curseur, et la
                // sourdine n'a pas d'équivalent sur ce chemin.
                if (direction == 1 || direction == -1) MiloVolume.step(this@MiloPlaybackService, direction)
            }
        }

        session = MediaSessionCompat(this, "Milo").apply {
            setCallback(SessionCallback())
            setPlaybackToRemote(volumeProvider)
            setSessionActivity(openAppIntent())
        }

        scope.launch {
            appVisible.collect { visible ->
                if (visible) {
                    connect()
                    if (!cardShown && state?.isPlaying == true) openCard()
                } else {
                    stopIfIdle()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.getStringExtra(EXTRA_COMMAND)) {
            COMMAND_PLAY -> play()
            COMMAND_PAUSE -> pause()
            COMMAND_NEXT -> sendCommand("next")
            COMMAND_PREVIOUS -> sendCommand("prev")
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        socket?.cancel()
        socket = null
        session.release()
        scope.cancel()
        super.onDestroy()
    }

    // MARK: - WebSocket

    private fun connect() {
        if (socket != null) return
        reconnectJob?.cancel()
        val request = Request.Builder().url(MiloApi.BASE_URL.replaceFirst("http", "ws") + "/ws").build()
        socket = socketClient.newWebSocket(request, Listener())
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            // Milō répond à `ready` par son état complet.
            webSocket.send("""{"type":"ready"}""")
            scope.launch {
                if (socket !== webSocket) return@launch
                reconnectAttempts = 0
                unreachableJob?.cancel()
                Log.i(TAG, "WebSocket ouvert")
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            scope.launch { if (socket === webSocket) handle(text) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket, "fermé ($code)")

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(webSocket, t.toString())

        private fun lost(webSocket: WebSocket, why: String) {
            scope.launch {
                if (socket !== webSocket) return@launch
                socket = null
                Log.i(TAG, "WebSocket perdu : $why")
                onUnreachable()
            }
        }
    }

    /**
     * Milō ne répond plus : on retente, avec un délai qui s'allonge, tant que
     * quelqu'un en a besoin. Une coupure n'est pas une fin de lecture : la
     * carte ne se ferme qu'au bout de [UNREACHABLE_GRACE_MS], le temps qu'un
     * Wi-Fi se réassocie — hors de la maison, typiquement.
     */
    private fun onUnreachable() {
        if (cardShown && unreachableJob?.isActive != true) {
            unreachableJob = scope.launch {
                delay(UNREACHABLE_GRACE_MS)
                Log.i(TAG, "Milō injoignable, carte fermée")
                closeCard()
            }
        }
        if (!appVisible.value && !cardShown) {
            stopSelf()
            return
        }
        reconnectAttempts++
        val backoff = minOf(1_000L shl minOf(reconnectAttempts - 1, 5), 30_000L)
        reconnectJob = scope.launch {
            delay((backoff * (0.75 + Math.random() * 0.5)).toLong())
            if (appVisible.value || cardShown) connect() else stopSelf()
        }
    }

    private fun handle(text: String) {
        val message = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }
        val timestamp = message.optDouble("timestamp", Double.NaN)
        if (!timestamp.isNaN()) serverClockOffset = System.currentTimeMillis() / 1000.0 - timestamp
        val data = message.optJSONObject("data") ?: return

        when (message.optString("category") + "/" + message.optString("type")) {
            "system/initial_state" -> data.optJSONObject("state")?.let(MiloAudioState::parse)?.let(::onState)
            "source/state" -> MiloAudioState.parse(data)?.let(::onState)
            "source/position" -> {
                val current = state ?: return
                val s = current.session ?: return
                if (data.optString("session_id") != s.id) return
                val anchor = data.optJSONObject("position")?.let(MiloAudioState::parseAnchor) ?: return
                state = current.copy(session = s.copy(position = anchor))
                render()
            }
            "volume/volume_changed" -> {
                val volume = data.optJSONObject("state")?.optDouble("global_volume", Double.NaN) ?: return
                if (!volume.isNaN()) {
                    volumeProvider.currentVolume = (volume * VOLUME_MAX).roundToInt().coerceIn(0, VOLUME_MAX)
                    syncRoute()
                }
            }
        }
    }

    // MARK: - La carte

    private fun onState(new: MiloAudioState) {
        state = new
        val now = SystemClock.elapsedRealtime()
        if (new.isPlaying) lastPlayingAt = now

        when {
            new.source == "none" -> closeCard()
            !cardShown -> if (new.isPlaying && appVisible.value) openCard() else stopIfIdle()
            else -> {
                render()
                scheduleIdleClose()
            }
        }
    }

    /**
     * Cinq minutes après la fin de la lecture, la carte se ferme. Choisir une
     * autre source ne relance pas ce délai : il court depuis la dernière
     * lecture, comme côté Milō (`SESSION_IDLE_GRACE_S`).
     */
    private fun scheduleIdleClose() {
        idleJob?.cancel()
        if (state?.isPlaying == true) return
        val remaining = IDLE_GRACE_MS - (SystemClock.elapsedRealtime() - lastPlayingAt)
        idleJob = scope.launch {
            delay(remaining.coerceAtLeast(0))
            Log.i(TAG, "Plus de lecture depuis cinq minutes, carte fermée")
            closeCard()
        }
    }

    private fun openCard() {
        session.isActive = true
        cardShown = true
        render()
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
            Log.i(TAG, "Carte ouverte")
            syncRoute()
        } catch (e: Exception) {
            // Android refuse un premier plan demandé depuis l'arrière-plan.
            Log.w(TAG, "Carte refusée : $e")
            cardShown = false
            session.isActive = false
        }
        scheduleIdleClose()
    }

    private fun closeCard() {
        idleJob?.cancel()
        unreachableJob?.cancel()
        if (cardShown) {
            cardShown = false
            session.isActive = false
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            syncRoute()
        }
        stopIfIdle()
    }

    /** La session de routage suit la carte et le volume. */
    private fun syncRoute() = MiloRouteProvider.update(this, cardShown, volumeProvider.currentVolume)

    private fun stopIfIdle() {
        if (!appVisible.value && !cardShown) stopSelf()
    }

    /** Ce que la carte nomme : la piste, sinon la carte de la source. */
    private fun shown(state: MiloAudioState) =
        state.shown { getString(R.string.cd_untitled_track, it) } ?: MiloSourceCard.card(state)

    private fun render() {
        val state = state ?: return
        val shown = shown(state)

        if (shown.artwork != artworkPath) {
            artworkPath = shown.artwork
            artwork = null
            artworkJob?.cancel()
            shown.artwork?.let { path ->
                artworkJob = scope.launch {
                    val bitmap = MiloApi.artwork(path)
                    if (artworkPath == path) {
                        artwork = bitmap
                        render()
                    }
                }
            }
        }

        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, state.source + ":" + shown.title)
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, shown.title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, shown.artist)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, shown.album)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, shown.durationMs ?: -1)
                .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, artwork)
                .build()
        )
        session.setPlaybackState(playbackState(state))

        if (cardShown) {
            try {
                NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification())
            } catch (_: SecurityException) {
                // Sans la permission des notifications : la session média reste.
            }
        }
    }

    private fun playbackState(state: MiloAudioState): PlaybackStateCompat {
        val s = state.session
        val playbackState = when (s?.phase) {
            MiloAudioState.Phase.PLAYING, MiloAudioState.Phase.CONNECTED -> PlaybackStateCompat.STATE_PLAYING
            MiloAudioState.Phase.LOADING -> PlaybackStateCompat.STATE_BUFFERING
            else -> PlaybackStateCompat.STATE_PAUSED
        }

        // La formule unique du fil : `ms + (now − at) × 1000 × rate` en lecture,
        // bornée à la durée. L'instant `at` est sur l'horloge de Milō.
        var position = PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN
        var speed = 0f
        val anchor = s?.position
        if (anchor != null) {
            val playing = s.phase == MiloAudioState.Phase.PLAYING
            val serverNow = System.currentTimeMillis() / 1000.0 - serverClockOffset
            var ms = anchor.ms + if (playing) (serverNow - anchor.at) * 1000 * anchor.rate else 0.0
            ms = ms.coerceAtLeast(0.0)
            s.durationMs?.let { ms = ms.coerceAtMost(it.toDouble()) }
            position = ms.toLong()
            if (playing) speed = anchor.rate.toFloat()
        } else if (state.session == null) {
            position = 0
        }

        val controls = state.lockScreenControls
        var actions = 0L
        if (state.playCommand in controls) actions = actions or PlaybackStateCompat.ACTION_PLAY
        if (state.pauseCommand in controls) actions = actions or PlaybackStateCompat.ACTION_PAUSE
        if ("playpause" in controls) actions = actions or PlaybackStateCompat.ACTION_PLAY_PAUSE
        if ("next" in controls) actions = actions or PlaybackStateCompat.ACTION_SKIP_TO_NEXT
        if ("prev" in controls) actions = actions or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
        if ("seek" in controls) actions = actions or PlaybackStateCompat.ACTION_SEEK_TO
        if ("skip" in controls) {
            actions = actions or PlaybackStateCompat.ACTION_REWIND or PlaybackStateCompat.ACTION_FAST_FORWARD
        }

        return PlaybackStateCompat.Builder()
            .setState(playbackState, position, speed, SystemClock.elapsedRealtime())
            .setActions(actions)
            .build()
    }

    private fun buildNotification(): Notification {
        val state = state
        val shown = state?.let(::shown)
        val controls = state?.lockScreenControls.orEmpty()
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_milo)
            .setContentTitle(shown?.title ?: getString(R.string.app_name))
            .setContentText(shown?.artist)
            .setLargeIcon(artwork)
            .setContentIntent(openAppIntent())
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(true)

        // Les boutons, pour les versions d'Android qui ne les tirent pas de la
        // session elle-même (avant Android 13).
        val compact = mutableListOf<Int>()
        fun add(icon: Int, label: Int, command: String) {
            builder.addAction(icon, getString(label), commandIntent(command))
            compact += compact.size
        }
        if ("prev" in controls) add(android.R.drawable.ic_media_previous, R.string.playback_previous, COMMAND_PREVIOUS)
        if (state?.isPlaying == true) {
            if (state.pauseCommand in controls || "playpause" in controls) {
                add(android.R.drawable.ic_media_pause, R.string.playback_pause, COMMAND_PAUSE)
            }
        } else if (state != null && (state.playCommand in controls || "playpause" in controls)) {
            add(android.R.drawable.ic_media_play, R.string.playback_play, COMMAND_PLAY)
        }
        if ("next" in controls) add(android.R.drawable.ic_media_next, R.string.playback_next, COMMAND_NEXT)

        return builder.setStyle(
            androidx.media.app.NotificationCompat.MediaStyle()
                .setMediaSession(session.sessionToken)
                .setShowActionsInCompactView(*compact.take(3).toIntArray())
        ).build()
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun commandIntent(command: String): PendingIntent = PendingIntent.getService(
        this, command.hashCode(),
        Intent(this, MiloPlaybackService::class.java).putExtra(EXTRA_COMMAND, command),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    // MARK: - Commandes

    private fun play() {
        val state = state ?: return
        sendCommand(if (state.playCommand in state.lockScreenControls) state.playCommand else "playpause")
    }

    private fun pause() {
        val state = state ?: return
        sendCommand(if (state.pauseCommand in state.lockScreenControls) state.pauseCommand else "playpause")
    }

    /** N'envoie que ce que la source accepte maintenant ; le reste serait refusé. */
    private fun sendCommand(command: String, data: JSONObject? = null) {
        val state = state ?: return
        if (state.source == "none" || command !in state.lockScreenControls) return
        scope.launch { MiloApi.control(state.source, command, data) }
    }

    private inner class SessionCallback : MediaSessionCompat.Callback() {
        override fun onPlay() = play()
        override fun onPause() = pause()
        override fun onSkipToNext() = sendCommand("next")
        override fun onSkipToPrevious() = sendCommand("prev")
        override fun onSeekTo(pos: Long) = sendCommand("seek", JSONObject().put("position_ms", pos))
        override fun onRewind() = sendCommand("skip", JSONObject().put("seconds", -15))
        override fun onFastForward() = sendCommand("skip", JSONObject().put("seconds", 30))
    }

    companion object {
        /** Vrai tant qu'une fenêtre de l'app est visible : la seule condition où une carte peut s'ouvrir. */
        val appVisible = MutableStateFlow(false)

        fun start(context: Context) {
            context.startService(Intent(context, MiloPlaybackService::class.java))
        }

        /** Met Milō en pause (la radio s'arrête), par le service qui tient la carte. */
        fun pause(context: Context) {
            context.startService(Intent(context, MiloPlaybackService::class.java).putExtra(EXTRA_COMMAND, COMMAND_PAUSE))
        }

        private const val TAG = "MiloPlayback"
        private const val CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 1
        private const val VOLUME_MAX = 100

        private const val EXTRA_COMMAND = "command"
        private const val COMMAND_PLAY = "play"
        private const val COMMAND_PAUSE = "pause"
        private const val COMMAND_NEXT = "next"
        private const val COMMAND_PREVIOUS = "previous"

        /** La grâce de Milō après la fin d'une lecture (`SESSION_IDLE_GRACE_S`). */
        private const val IDLE_GRACE_MS = 5 * 60_000L

        /** Comme l'app iOS : deux passes manquées, une dizaine de secondes. */
        private const val UNREACHABLE_GRACE_MS = 10_000L

        /**
         * Le client de l'app, sans délai de lecture : un WebSocket reste
         * silencieux entre deux changements. Les pings d'OkHttp, auxquels Milō
         * répond, disent qu'il est toujours là.
         */
        private val socketClient = MiloApi.client.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
