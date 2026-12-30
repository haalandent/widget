package no.haalandent.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Profilbilder (rad.bilde = sti med ?v=versjon). Hentes med widget-tokenet ved datahenting,
 * lagres runde og små i cacheDir/bilder/, og leses derfra når widgeten tegnes.
 * Ny versjon = ny sti = ny fil.
 */
object Bilder {
    private const val PIKSLER = 72

    private fun fil(c: Context, m: Modul, sti: String): File {
        val h = MessageDigest.getInstance("SHA-1").digest("${m.id}|$sti".toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(File(c.cacheDir, "bilder").apply { mkdirs() }, "$h.png")
    }

    /** Ferdig bilde fra cache, eller null (da vises fargestripen). */
    fun lokal(c: Context, m: Modul?, sti: String?): Bitmap? {
        if (m == null || sti == null) return null
        val f = fil(c, m, sti)
        return if (f.exists()) BitmapFactory.decodeFile(f.path) else null
    }

    /** Motiv (tema.motiv i form streak): lagret uten beskjæring, maks 440 px. */
    fun lokalRaa(c: Context, m: Modul?, sti: String?): Bitmap? = lokal(c, m, sti?.let { "raa|$it" })

    /** Henter bildene `data` peker på (rad.bilde, tema.motiv) og som mangler i cache. Feil ignoreres. */
    suspend fun forhandsHent(c: Context, m: Modul, data: JSONObject) = withContext(Dispatchers.IO) {
        if (m.erDemo) return@withContext
        val token = Lager.token(m) ?: return@withContext
        val a = data.optJSONArray("rader")
        val stier = if (a == null) emptySet()
            else (0 until a.length()).mapNotNull { a.optJSONObject(it)?.str("bilde") }.toSet()
        for (sti in stier) {
            val f = fil(c, m, sti)
            if (f.exists()) continue
            hent(m, token, sti)?.let { raa -> f.outputStream().use { rundt(raa).compress(Bitmap.CompressFormat.PNG, 100, it) } }
        }
        data.optJSONObject("tema")?.str("motiv")?.let { sti ->
            val f = fil(c, m, "raa|$sti")
            if (!f.exists()) hent(m, token, sti)?.let { raa ->
                val skala = minOf(1f, 440f / maxOf(raa.width, raa.height))
                val liten = if (skala < 1f) Bitmap.createScaledBitmap(raa, (raa.width * skala).toInt(),
                    (raa.height * skala).toInt(), true) else raa
                f.outputStream().use { liten.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        }
    }

    private fun hent(m: Modul, token: String, sti: String): Bitmap? = runCatching {
        val con = URL(m.url + sti).openConnection() as HttpURLConnection
        try {
            con.connectTimeout = 10_000
            con.readTimeout = 15_000
            con.setRequestProperty("Authorization", "Bearer $token")
            if (con.responseCode != 200) null
            else con.inputStream.use { BitmapFactory.decodeStream(it) }
        } finally {
            con.disconnect()
        }
    }.getOrNull()

    private fun rundt(b: Bitmap): Bitmap {
        val side = minOf(b.width, b.height)
        val kvadrat = Bitmap.createBitmap(b, (b.width - side) / 2, (b.height - side) / 2, side, side)
        val liten = Bitmap.createScaledBitmap(kvadrat, PIKSLER, PIKSLER, true)
        val ut = Bitmap.createBitmap(PIKSLER, PIKSLER, Bitmap.Config.ARGB_8888)
        val maling = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(liten, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        Canvas(ut).drawCircle(PIKSLER / 2f, PIKSLER / 2f, PIKSLER / 2f, maling)
        return ut
    }
}
