package com.miloandroid

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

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

    /** Ce que le widget lit de `GET /api/volume/state`. */
    data class VolumeState(val volumeDb: Double, val muted: Boolean, val canControl: Boolean)

    /**
     * `null` si Milō ne répond pas. `any_volume_control` faux : aucun appareil
     * ne passe son volume par Milō, et les boutons n'y feraient rien.
     */
    suspend fun volumeState(): VolumeState? = withContext(Dispatchers.IO) {
        try {
            val (status, text) = request("GET", "/api/volume/state", timeoutMs = 3_000)
            if (status !in 200..299) return@withContext null
            val data = JSONObject(text).getJSONObject("data")
            VolumeState(
                volumeDb = data.getDouble("global_volume_db"),
                muted = data.optBoolean("global_mute", false),
                canControl = data.optBoolean("any_volume_control", true),
            )
        } catch (_: Exception) {
            null
        }
    }

    /** L'état audio, ou `null` si Milō ne répond pas ou que l'état ne se lit pas. */
    suspend fun audioState(): MiloAudioState? = withContext(Dispatchers.IO) {
        try {
            val (status, text) = request("GET", "/api/audio/state", timeoutMs = 3_000)
            if (status in 200..299) MiloAudioState.parse(JSONObject(text)) else null
        } catch (e: Exception) {
            Log.w(TAG, "État audio illisible : $e")
            null
        }
    }

    /**
     * Envoie une commande à la source qui la reçoit : `/api/audio/control/{source}`
     * s'adresse à une source précise, il n'existe pas de commande « au système ».
     * Rend vrai si Milō l'a acceptée ; une commande que la source ne connaît
     * pas répond 400. Jamais rejouée : un `next` rejoué sauterait deux pistes.
     */
    suspend fun control(source: String, command: String, data: JSONObject? = null): Boolean =
        withContext(Dispatchers.IO) {
            val body = JSONObject().put("command", command)
            if (data != null) body.put("data", data)
            try {
                val (status, text) = request("POST", "/api/audio/control/$source", body.toString(), timeoutMs = 2_500)
                Log.i(TAG, "$command → $source : HTTP $status ${text.take(120)}")
                status in 200..299
            } catch (e: IOException) {
                Log.w(TAG, "$command → $source : $e")
                false
            }
        }

    /**
     * Règle le volume global de Milō en absolu, entre 0 et 1 : l'échelle que
     * Milō normalise lui-même sur ses bornes, sans conversion en décibels ici
     * (convertir avec des bornes gardées côté app est ce qui a fait diverger
     * l'app iOS et Milō).
     */
    suspend fun setGlobalVolume(level: Double): Boolean = withContext(Dispatchers.IO) {
        val body = JSONObject().put("volume", level.coerceIn(0.0, 1.0)).put("show_bar", true).toString()
        try {
            request("PATCH", "/api/volume/global", body, timeoutMs = 2_500).first == 200
        } catch (_: IOException) {
            false
        }
    }

    /** Une adresse de Milō (`/api/...`, `/now-playing/...`) ou déjà absolue. */
    fun absoluteUrl(path: String) = if (path.startsWith("http://") || path.startsWith("https://")) path else BASE_URL + path

    /**
     * Une pochette, réduite à [maxPx] de côté : la carte n'en affiche pas
     * davantage, et une image pleine taille pèserait sur la session média.
     */
    suspend fun artwork(path: String, maxPx: Int = 512): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val response = client.newCall(Request.Builder().url(absoluteUrl(path)).build()).execute()
            val bytes = response.use { if (it.isSuccessful) it.body?.bytes() else null } ?: return@withContext null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= maxPx && bounds.outHeight / (sample * 2) >= maxPx) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: Exception) {
            null
        }
    }

    private const val TAG = "MiloApi"

    /** Un seul client pour l'app : le WebSocket du lecteur passe aussi par lui. */
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    /** Bloquant : à appeler hors du fil principal. Rend le code HTTP et le corps. */
    private fun request(method: String, path: String, body: String? = null, timeoutMs: Int): Pair<Int, String> {
        val request = Request.Builder()
            .url(BASE_URL + path)
            .method(method, body?.toRequestBody("application/json".toMediaType()))
            .header("Cache-Control", "no-cache")
            .build()
        val call = client.newBuilder()
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .build()
            .newCall(request)
        return call.execute().use { it.code to (it.body?.string() ?: "") }
    }
}
