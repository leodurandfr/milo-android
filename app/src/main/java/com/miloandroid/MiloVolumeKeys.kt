package com.miloandroid

import android.content.Context
import android.os.SystemClock
import android.view.KeyEvent

/**
 * Les boutons de volume du téléphone règlent Milō, tant que son interface est
 * affichée. Ailleurs (Milō injoignable, écran d'erreur), ils gardent leur rôle
 * habituel.
 *
 * Sur iOS, il faut détourner le volume système pour lire les appuis ; Android
 * les livre comme des touches, qu'il suffit de consommer.
 */
class MiloVolumeKeys(private val context: Context) {

    /** Vrai quand l'interface de Milō est affichée et que Milō répond. */
    var enabled = false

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

        MiloVolume.step(context, direction)
        return true
    }

    private companion object {
        const val REPEAT_INTERVAL_MS = 150L
    }
}
