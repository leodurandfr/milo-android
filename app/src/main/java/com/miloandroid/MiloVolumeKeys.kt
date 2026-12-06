package com.miloandroid

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Les boutons de volume du téléphone règlent Milō, tant que son interface est
 * affichée. Ailleurs (Milō injoignable, écran d'erreur), ils gardent leur rôle
 * habituel.
 *
 * Sur iOS, il faut détourner le volume système pour lire les appuis ; Android
 * les livre comme des touches, qu'il suffit de consommer.
 */
class MiloVolumeKeys(private val context: Context, private val scope: CoroutineScope) {

    /** Vrai quand l'interface de Milō est affichée et que Milō répond. */
    var enabled = false

    private var pendingDelta = 0.0
    private var sender: Job? = null
    private var lastRepeatAt = 0L

    /** Rend vrai si l'événement a été consommé. */
    fun handle(event: KeyEvent): Boolean {
        if (!enabled) return false
        val direction = when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> 1
            KeyEvent.KEYCODE_VOLUME_DOWN -> -1
            else -> return false
        }
        // Le relâchement est consommé aussi : sinon le système joue son
        // propre retour (bip, curseur de volume du téléphone).
        if (event.action != KeyEvent.ACTION_DOWN) return true

        // Un bouton maintenu se répète une vingtaine de fois par seconde :
        // un cran tous les `repeatInterval` suffit, et reste lisible à l'oreille.
        if (event.repeatCount > 0) {
            val now = SystemClock.uptimeMillis()
            if (now - lastRepeatAt < REPEAT_INTERVAL_MS) return true
            lastRepeatAt = now
        }

        send(direction * MiloApi.volumeStep(context))
        return true
    }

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
                Log.i(TAG, "Milō ${if (chunk > 0) "+" else ""}$chunk dB → ${applied ?: "échec"}")
            }
        }
    }

    private companion object {
        const val TAG = "MiloVolumeKeys"
        const val REPEAT_INTERVAL_MS = 150L

        /** Ce que `/api/volume/adjust` accepte en une fois : déjà plus que toute la course de Milō. */
        const val MAX_DELTA_DB = 60.0
    }
}
