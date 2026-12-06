package com.miloandroid

import org.json.JSONArray
import org.json.JSONObject

/**
 * L'état audio de Milō, tel que `GET /api/audio/state` et l'événement
 * `source/state` le portent. Même lecture que `MiloAudioState.swift` (Milo-iOS
 * et Milo-Mac) : le contrat est la section « Développeurs : le fil » du
 * document des états audio de Milō, pas ce fichier.
 *
 * Seul ce que l'écran verrouillé lit est décodé. Tout champ est toujours
 * présent ; une valeur absente vaut `null`, jamais une chaîne vide.
 */
data class MiloAudioState(
    /** La source choisie, `none` sans source. */
    val source: String,
    val session: Session?,
    /** Les commandes que `POST /api/audio/control/{source}` accepte maintenant. */
    val controls: List<String>,
    /** Ce que « lecture » relancerait ; seulement sans session. */
    val resume: Resume?,
    /** La piste courante du disque, pour un CD. */
    val cdTrack: Int?,
) {
    enum class Phase { LOADING, PLAYING, PAUSED, CONNECTED }

    data class Session(
        val id: String,
        val phase: Phase,
        val title: String?,
        val artist: String?,
        val album: String?,
        val artwork: String?,
        val senders: List<String>,
        val durationMs: Long?,
        val position: Anchor?,
    )

    /** La position comme ancrage : `ms` à l'instant `at` (horloge de Milō), à la vitesse `rate`. */
    data class Anchor(val ms: Long, val at: Double, val rate: Double)

    data class Resume(
        val title: String?,
        val artist: String?,
        val album: String?,
        val artwork: String?,
        val durationMs: Long?,
    )

    /** Ce qu'une carte montre : la session, sinon la reprise. */
    data class Shown(
        val title: String,
        val artist: String?,
        val album: String?,
        val artwork: String?,
        val durationMs: Long?,
        val isSession: Boolean,
    )

    val isPlaying get() = session?.phase == Phase.PLAYING

    /**
     * La session quand elle a un titre, sinon la reprise quand elle en a un.
     * Une session `connected` (un émetteur dont Milō ne sait pas s'il joue)
     * ne nomme sa piste qu'avec un titre, un artiste et une pochette : la
     * règle de l'écran de Milō (D14), de son push et des apps Apple. Une
     * piste de CD sans titre se nomme par son numéro, sous [untitledTrack].
     */
    fun shown(untitledTrack: (Int) -> String): Shown? {
        val untitled = cdTrack?.let(untitledTrack)
        val s = session
        if (s != null && (s.phase != Phase.CONNECTED || namesItsTrack(s))) {
            val title = s.title ?: untitled
            if (title != null) return Shown(title, s.artist, s.album, s.artwork, s.durationMs, true)
        }
        val r = resume
        if (r != null) {
            val title = r.title ?: untitled
            if (title != null) return Shown(title, r.artist, r.album, r.artwork, r.durationMs, false)
        }
        return null
    }

    /**
     * Les commandes que l'écran verrouillé peut offrir. Sans session,
     * seulement reprendre ce que la carte nomme : la même règle que
     * `lock_screen_controls` côté Milō et que l'app iOS.
     */
    val lockScreenControls: List<String>
        get() = if (session != null) controls else controls.filter { it in RESUME_COMMANDS }

    /**
     * La radio a sa propre table : un flux ne se met pas en pause, il
     * s'arrête, et sa reprise relance la station. Les mêmes noms que l'app iOS.
     */
    val playCommand get() = if (source == "radio") "resume_playback" else "resume"
    val pauseCommand get() = if (source == "radio") "stop" else "pause"

    /** La commande qui bascule lecture et pause, si la source en offre une maintenant. */
    val toggleCommand: String?
        get() {
            val controls = lockScreenControls
            return when {
                isPlaying && pauseCommand in controls -> pauseCommand
                !isPlaying && playCommand in controls -> playCommand
                "playpause" in controls -> "playpause"
                else -> null
            }
        }

    companion object {
        val RESUME_COMMANDS = setOf("resume", "resume_playback")

        private fun namesItsTrack(s: Session) = s.title != null && s.artist != null && s.artwork != null

        /** `null` pour un état que cette version ne sait pas lire. */
        fun parse(json: JSONObject): MiloAudioState? = try {
            val details = json.optJSONObject("details")
            MiloAudioState(
                source = json.getString("source"),
                session = json.optJSONObject("session")?.let(::parseSession),
                controls = json.getJSONArray("controls").strings(),
                resume = json.optJSONObject("resume")?.let {
                    Resume(it.str("title"), it.str("artist"), it.str("album"), it.str("artwork"), it.long("duration_ms"))
                },
                cdTrack = if (details?.optString("kind") == "cd") details.long("current_track")?.toInt() else null,
            )
        } catch (_: Exception) {
            null
        }

        private fun parseSession(it: JSONObject) = Session(
            id = it.getString("id"),
            phase = Phase.valueOf(it.getString("phase").uppercase()),
            title = it.str("title"),
            artist = it.str("artist"),
            album = it.str("album"),
            artwork = it.str("artwork"),
            senders = it.optJSONArray("senders")?.strings() ?: emptyList(),
            durationMs = it.long("duration_ms"),
            position = it.optJSONObject("position")?.let(::parseAnchor),
        )

        fun parseAnchor(it: JSONObject) = Anchor(it.getLong("ms"), it.getDouble("at"), it.optDouble("rate", 1.0))

        /** Milō ne publie jamais de chaîne vide ; en lire une comme absente ne coûte rien. */
        private fun JSONObject.str(key: String): String? =
            if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

        private fun JSONObject.long(key: String): Long? = if (isNull(key) || !has(key)) null else optLong(key)

        private fun JSONArray.strings() = (0 until length()).map { getString(it) }
    }
}

/**
 * La carte d'une source quand rien n'est nommé : son nom sur son icône du
 * dock, et qui émet. **La même table que `SOURCE_CARDS` côté Milō et que
 * `MiloSourceCard` sur iOS** : des libellés français figés, Milō ne
 * connaissant pas la langue du téléphone.
 */
object MiloSourceCard {
    private val sources = mapOf(
        "spotify" to ("Spotify" to "spotify"),
        "qobuz" to ("Qobuz" to "qobuz"),
        "tidal" to ("TIDAL" to "tidal"),
        "airplay" to ("AirPlay" to "airplay"),
        "bluetooth" to ("Bluetooth" to "bluetooth"),
        "mac" to ("Récepteur macOS" to "macos"),
        "radio" to ("Webradio" to "radio"),
        "podcast" to ("Podcasts" to "podcast"),
        "music_library" to ("Bibliothèque" to "music-library"),
        "cd" to ("Lecteur CD" to "cd"),
    )
    private val milo = "Milō" to "milo"

    fun card(state: MiloAudioState): MiloAudioState.Shown {
        val (title, icon) = sources[state.source] ?: milo
        val senders = state.session?.senders.orEmpty()
        return MiloAudioState.Shown(
            title = title,
            artist = senders.takeIf { it.isNotEmpty() }?.joinToString(", "),
            album = null,
            artwork = "/now-playing/$icon.jpg",
            durationMs = null,
            isSession = state.session != null,
        )
    }
}
