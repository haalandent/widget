package no.haalandent.widget

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.glance.GlanceId
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.updateAll
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit

/** Nøkler i hver widgets Glance-tilstand. */
object N {
    val modul = stringPreferencesKey("modul")
    val type = stringPreferencesKey("type")
    val param = stringPreferencesKey("param")
    val data = stringPreferencesKey("data")
    val feil = stringPreferencesKey("feil")
    val hentet = longPreferencesKey("hentet")
    val melding = stringPreferencesKey("melding")   // fra siste handling, vises til neste henting
    val venter = stringPreferencesKey("venter")     // "<knapp-id>|<epoch ms>" mens et kall pågår
    val maned = stringPreferencesKey("maned")       // månedswidget: bladd til YYYY-MM (null = denne)
    val navTid = longPreferencesKey("navTid")       // da det sist ble bladd
    val henter = longPreferencesKey("henter")       // satt ved ↻/blading til hentingen er ferdig
}

/** Etter så lang tid uten blading går månedswidgeten tilbake til inneværende måned. */
const val BLAD_TILBAKE_MS = 15 * 60_000L

object Oppdatering {

    /** Henter data for én widget og tegner den på nytt. */
    suspend fun hentWidget(c: Context, id: GlanceId, beholdMelding: Boolean = false) {
        val p: Preferences = les(c, id)
        val modul = Lager.modul(c, p[N.modul])
        val type = p[N.type]
        if (modul == null || type == null) {
            settFeil(c, id, if (p[N.modul] == null) null else "Modulen er fjernet. Sett opp widgeten på nytt.")
            return
        }
        // Bladd måned: med i spørringen, men glem den etter en stund
        var maned = p[N.maned]
        if (maned != null && System.currentTimeMillis() - (p[N.navTid] ?: 0L) > BLAD_TILBAKE_MS) {
            endre(c, id) { it.remove(N.maned) }
            maned = null
        }
        val param = listOfNotNull(p[N.param]?.takeIf { it.isNotBlank() }, maned?.let { "maned=$it" })
            .joinToString("&")
        try {
            val data = Api.hent(c, modul, type, param)
            Bilder.forhandsHent(c, modul, data)
            endre(c, id) {
                it[N.data] = data.toString()
                it.remove(N.feil)
                it.remove(N.henter)
                if (!beholdMelding) it.remove(N.melding)
                it[N.hentet] = System.currentTimeMillis()
            }
        } catch (e: Exception) {
            settFeil(c, id, e.message ?: "Feil")
        }
        widgetFor(c, id).update(c, id)
        planleggTegning(c)
    }

    private suspend fun settFeil(c: Context, id: GlanceId, melding: String?) {
        endre(c, id) {
            it.remove(N.henter)
            if (melding == null) {
                it.remove(N.feil)
            } else {
                it[N.feil] = melding
            }
        }
        widgetFor(c, id).update(c, id)
    }

    suspend fun hentAlle(c: Context) {
        val m = GlanceAppWidgetManager(c)
        val ider = m.getGlanceIds(ListeWidget::class.java) + m.getGlanceIds(MaanedWidget::class.java) +
            m.getGlanceIds(KnappWidget::class.java) + m.getGlanceIds(StreakWidget::class.java)
        for (id in ider) hentWidget(c, id)
        planleggGyldigTil(c, ider)
    }

    /** Planlegg neste henting ut fra gyldig_til uten å hente noe nå. */
    suspend fun planlegg(c: Context) {
        val m = GlanceAppWidgetManager(c)
        planleggGyldigTil(c, m.getGlanceIds(ListeWidget::class.java) +
            m.getGlanceIds(MaanedWidget::class.java) + m.getGlanceIds(KnappWidget::class.java) +
            m.getGlanceIds(StreakWidget::class.java))
    }

    /** Neste henting senest ved laveste gyldig_til (minst 1 min fram). */
    private suspend fun planleggGyldigTil(c: Context, ider: List<GlanceId>) {
        val naa = System.currentTimeMillis()
        val tider = ider.mapNotNull { id ->
            val p = les(c, id)
            p[N.data]?.let { d ->
                runCatching {
                    OffsetDateTime.parse(JSONObject(d).getString("gyldig_til")).toInstant().toEpochMilli()
                }.getOrNull()
            }
        }
        val forste = tider.minOrNull() ?: return
        // Kort gyldig_til (f.eks. «Bekreft innen 10 s») skal respekteres: 1 s etter utløp, minst 3 s frem
        val forsinkelse = (forste - naa + 1_000L).coerceAtLeast(3_000L)
        WorkManager.getInstance(c).enqueueUniqueWork(
            "gyldig_til", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<Henter>()
                .setInitialDelay(forsinkelse, TimeUnit.MILLISECONDS)
                .setConstraints(nett())
                .build()
        )
    }

    /**
     * «Neste»-kortet endrer seg 1 t før start (grov tid -> nedtelling), ved start (-> «Nå») og ved
     * slutt (-> neste aktivitet). Tegn liste-widgetene på nytt da, uten nettkall.
     */
    suspend fun planleggTegning(c: Context) {
        val naa = OffsetDateTime.now()
        val grenser = GlanceAppWidgetManager(c).getGlanceIds(ListeWidget::class.java).flatMap { id ->
            val d = les(c, id)[N.data]
                ?: return@flatMap emptyList()
            runCatching { rader(JSONObject(d)) }.getOrDefault(emptyList())
                .filter { !it.heldag }
                .flatMap { r -> listOfNotNull(r.start?.minusMinutes(60), r.start, r.slutt) }
        }.filter { it.isAfter(naa) }
        // Midnatt: datoen bak ＋ (og datoskillene) skifter
        val midnatt = naa.toLocalDate().plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toOffsetDateTime()
        val forste = (grenser + midnatt).min()
        WorkManager.getInstance(c).enqueueUniqueWork(
            "tegn", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<Tegner>()
                .setInitialDelay(java.time.Duration.between(naa, forste).toMillis() + 1_000L, TimeUnit.MILLISECONDS)
                .build()
        )
    }

    private fun nett() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun startPeriodisk(c: Context) {
        WorkManager.getInstance(c).enqueueUniquePeriodicWork(
            "periodisk", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<Henter>(15, TimeUnit.MINUTES).setConstraints(nett()).build()
        )
    }

    fun hentNaa(c: Context) {
        WorkManager.getInstance(c).enqueueUniqueWork(
            "naa", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<Henter>().setConstraints(nett()).build()
        )
    }
}

/** Tegner liste-widgetene på nytt (uten nettkall) og planlegger neste gang. */
class Tegner(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        ListeWidget().updateAll(applicationContext)
        Oppdatering.planleggTegning(applicationContext)
        return Result.success()
    }
}

class Henter(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        Oppdatering.hentAlle(applicationContext)
        AlarmPlanlegger.synk(applicationContext)
        return Result.success()
    }
}
