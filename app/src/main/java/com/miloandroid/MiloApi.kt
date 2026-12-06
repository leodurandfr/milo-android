package com.miloandroid

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Ce qu'un sondage apprend de Milō. */
enum class MiloProbe {
    /** Rien ne répond : Milō est éteint, ou on n'est plus sur son réseau. */
    UNREACHABLE,

    /** nginx répond, le backend pas encore : Milō démarre, ou redémarre. */
    STARTING,

    /** Le backend répond : la page peut se charger et sortir de son logo. */
    READY,
}

/** L'accès HTTP à Milō, sur le réseau local. Mêmes routes que Milo-iOS. */
object MiloApi {

    const val BASE_URL = "http://milo.local"

    /** Pas de volume de repli, tant que `/api/settings/bulk` n'a pas répondu. Même valeur qu'iOS. */
    private const val VOLUME_STEP_FALLBACK_DB = 3.0

    private const val PREFS = "milo"
    private const val VOLUME_STEP_KEY = "volume_step_db"

    /**
     * Sonde le backend, pas la page.
     *
     * nginx sert la page dès qu'il démarre, bien avant le backend : sonder `/`
     * ferait charger la page pendant le démarrage de Milō, qui resterait alors
     * sur son logo (constaté sur iOS le 03/10/2026). Seuls les codes de
     * passerelle disent « backend absent » ; tout autre code vient du backend
     * lui-même, qui est donc là.
     */
    suspend fun probe(): MiloProbe = withContext(Dispatchers.IO) {
        try {
            val status = request("GET", "/api/audio/state", timeoutMs = 2_000).first
            if (status in 502..504) MiloProbe.STARTING else MiloProbe.READY
        } catch (_: IOException) {
            MiloProbe.UNREACHABLE
        }
    }

    /**
     * Ajuste le volume de Milō de [deltaDb] décibels ; `show_bar` fait
     * apparaître la barre de volume dans l'interface. Rend le niveau appliqué,
     * ou `null` si Milō a refusé ou n'a pas répondu.
     */
    suspend fun adjustVolume(deltaDb: Double): Double? = withContext(Dispatchers.IO) {
        val body = JSONObject().put("delta_db", deltaDb).put("show_bar", true).toString()
        try {
            val (status, text) = request("POST", "/api/volume/adjust", body, timeoutMs = 2_000)
            if (status !in 200..299) return@withContext null
            // L'API peut répondre 200 avec un échec : il se lit dans `status`.
            val json = JSONObject(text)
            if (json.optString("status") == "success" && json.has("volume_db")) json.getDouble("volume_db") else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Lit le pas de volume de l'interface (`step_interface_db`) et le mémorise.
     * `/api/settings/volume-steps` est en écriture seule : la lecture passe par
     * `/api/settings/bulk`. Un backend ancien répond sans ce bloc : on garde
     * alors la dernière valeur connue.
     */
    suspend fun syncVolumeStep(context: Context) = withContext(Dispatchers.IO) {
        try {
            val (status, text) = request("GET", "/api/settings/bulk", timeoutMs = 3_000)
            if (status !in 200..299) return@withContext
            val step = JSONObject(text).optJSONObject("volume_steps")?.optDouble("step_interface_db") ?: return@withContext
            if (step > 0) prefs(context).edit().putFloat(VOLUME_STEP_KEY, step.toFloat()).apply()
        } catch (_: Exception) {
        }
    }

    fun volumeStep(context: Context): Double {
        val step = prefs(context).getFloat(VOLUME_STEP_KEY, VOLUME_STEP_FALLBACK_DB.toFloat()).toDouble()
        return if (step > 0) step else VOLUME_STEP_FALLBACK_DB
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Bloquant : à appeler hors du fil principal. Rend le code HTTP et le corps. */
    private fun request(method: String, path: String, body: String? = null, timeoutMs: Int): Pair<Int, String> {
        val connection = URL(BASE_URL + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.useCaches = false
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return status to text
        } finally {
            connection.disconnect()
        }
    }
}
