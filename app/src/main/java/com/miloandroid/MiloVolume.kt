package com.miloandroid

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Les crans de volume envoyés à Milō, d'où qu'ils viennent : les boutons du
 * téléphone dans l'app, ou ceux de l'écran verrouillé par la session média.
 * Un seul expéditeur pour les deux, pour qu'ils ne se doublent pas.
 */
object MiloVolume {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pendingDelta = 0.0
    private var sender: Job? = null

    /** Le dernier niveau que Milō a confirmé, en dB ; `null` si le dernier envoi a échoué. */
    var lastApplied: Double? = null
        private set

    /** Un cran de l'interface vers le haut (+1) ou vers le bas (−1). */
    fun step(context: Context, direction: Int) = send(direction * MiloApi.volumeStep(context))

    /**
     * Cumule les crans et ne garde qu'une requête en vol : des requêtes
     * parallèles pouvaient arriver dans le désordre (constaté sur iOS). Ce qui
     * s'accumule pendant l'envoi part dans la requête suivante, en une fois.
     * Un échec n'est pas retenté : un cran perdu se rattrape d'un appui, un
     * cran rejoué en retard surprendrait.
     */
    private fun send(delta: Double) {
        pendingDelta += delta
        if (sender?.isActive == true) return
        sender = scope.launch {
            while (pendingDelta != 0.0) {
                val chunk = pendingDelta.coerceIn(-MAX_DELTA_DB, MAX_DELTA_DB)
                pendingDelta -= chunk
                val applied = MiloApi.adjustVolume(chunk)
                lastApplied = applied
                Log.i(TAG, "Milō ${if (chunk > 0) "+" else ""}$chunk dB → ${applied ?: "échec"}")
            }
        }
    }

    /** Attend que tous les crans en cours soient partis. */
    suspend fun awaitIdle() {
        sender?.join()
    }

    private const val TAG = "MiloVolume"

    /** Ce que `/api/volume/adjust` accepte en une fois : déjà plus que toute la course de Milō. */
    private const val MAX_DELTA_DB = 60.0
}
