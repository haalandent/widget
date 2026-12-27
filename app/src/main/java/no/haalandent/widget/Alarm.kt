package no.haalandent.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit

/** Én alarm fra GET /alarmer (kjoreregler 9). */
data class Alarm(
    val modulId: String, val id: String, val kl: Long, val ringKl: Long, val stoppKl: Long,
    val venter: Boolean, val ring: Boolean, val grunn: String?, val tittel: String, val tekst: String,
    val handling: String?,
    val knapp: String? = null,   // tittel på handlingsknappen (standard «Gitt»)
    val utsettMin: Int? = 10,    // null = ingen Utsett, ringer til kvittert eller stopp_kl
    val stoppTekst: String? = null,
    val url: String? = null,     // trykk på varsel/alarmskjerm åpner denne (bare https)
) {
    val nokkel get() = "$modulId|$id"

    companion object {
        fun fra(modulId: String, o: JSONObject): Alarm? = runCatching {
            fun ms(n: String) = OffsetDateTime.parse(o.getString(n)).toInstant().toEpochMilli()
            Alarm(
                modulId, o.getString("id"), ms("kl"), ms("ring_kl"), ms("stopp_kl"),
                o.optString("status") != "gitt", o.optBoolean("ring"), o.str("grunn"),
                o.optString("tittel", "Alarm"), o.optString("tekst"), o.str("handling"), o.str("knapp"),
                utsettMin = when {
                    !o.has("utsett_min") -> 10
                    o.isNull("utsett_min") -> null
                    else -> o.getInt("utsett_min").coerceIn(1, 24 * 60)
                },
                stoppTekst = o.str("stopp_tekst"),
                url = o.str("url")?.takeIf { it.startsWith("https://") },
            )
        }.getOrNull()

        fun liste(modulId: String, svar: JSONObject): List<Alarm> {
            val a = svar.optJSONArray("alarmer") ?: return emptyList()
            return (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { fra(modulId, it) } }
        }
    }
}

/**
 * Planlegger alarmene med AlarmManager.setAlarmClock (som klokke-appen; går gjennom Doze).
 * Siste svar per modul lagres, så alarmene kan planlegges på nytt uten nett (omstart, tidssone).
 * Lokalt per alarm: «utsatt til» (Utsett / ubesvart) og «stoppet» (Stopp trykket).
 */
object AlarmPlanlegger {
    const val TEST = "test|test"
    private fun p(c: Context) = c.getSharedPreferences("alarm", Context.MODE_PRIVATE)

    private fun objekt(c: Context, navn: String) =
        runCatching { JSONObject(p(c).getString(navn, "{}")!!) }.getOrDefault(JSONObject())

    private fun lagreObjekt(c: Context, navn: String, o: JSONObject) =
        p(c).edit().putString(navn, o.toString()).apply()

    /** Siste kjente alarmer for modulen (fra cache). */
    fun kjente(c: Context, modulId: String): List<Alarm> =
        runCatching { Alarm.liste(modulId, JSONObject(p(c).getString("svar_$modulId", "{}")!!)) }
            .getOrDefault(emptyList())

    fun finn(c: Context, nokkel: String): Alarm? {
        val modulId = nokkel.substringBefore("|")
        return kjente(c, modulId).firstOrNull { it.nokkel == nokkel }
    }

    fun utsett(c: Context, nokkel: String, til: Long) =
        lagreObjekt(c, "utsatt", objekt(c, "utsatt").put(nokkel, til))

    fun stopp(c: Context, nokkel: String) =
        lagreObjekt(c, "stoppet", objekt(c, "stoppet").put(nokkel, System.currentTimeMillis()))

    /** Hent /alarmer for alle moduler med alarm på, lagre og planlegg. Feil -> behold cache. */
    suspend fun synk(c: Context) {
        var gyldig = Long.MAX_VALUE
        for (m in Lager.moduler(c)) {
            if (m.alarmValg == null) continue
            runCatching { Api.alarmerAlle(c, m) }.onSuccess { svar ->
                p(c).edit().putString("svar_${m.id}", svar.toString()).apply()
                svar.str("gyldig_til")?.let { tid(it) }?.let { gyldig = minOf(gyldig, it.toInstant().toEpochMilli()) }
            }
        }
        planlegg(c)
        if (gyldig != Long.MAX_VALUE) {
            val forsinkelse = (gyldig - System.currentTimeMillis()).coerceAtLeast(60_000L)
            WorkManager.getInstance(c).enqueueUniqueWork("alarm_gyldig", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<AlarmSynk>().setInitialDelay(forsinkelse, TimeUnit.MILLISECONDS).build())
        }
    }

    /** Straks, som hastejobb (vekking fra modulen via UnifiedPush). */
    fun synkStraks(c: Context) {
        WorkManager.getInstance(c).enqueueUniqueWork("alarm_vekk", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<AlarmSynk>()
                .setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build())
    }

    /** Snarest (etter handling, når appen åpnes, ved omstart). */
    fun synkSnart(c: Context) {
        WorkManager.getInstance(c).enqueueUniqueWork("alarm_synk", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<AlarmSynk>().build())
    }

    /** Ønsket ringetid, eller null hvis alarmen ikke skal planlegges. */
    fun ringetid(c: Context, a: Alarm, naa: Long = System.currentTimeMillis()): Long? {
        if (!a.ring || !a.venter || a.ringKl > a.stoppKl || naa >= a.stoppKl) return null
        if (objekt(c, "stoppet").has(a.nokkel)) return null
        val t = objekt(c, "utsatt").optLong(a.nokkel, 0L).takeIf { it > 0 } ?: a.ringKl
        if (t >= a.stoppKl) return null
        return maxOf(t, naa + 5_000L) // passert (f.eks. telefonen var av): ring straks
    }

    /** Alarmer som skal ringe, med tid (for visning i appen). */
    fun planlagte(c: Context): List<Pair<Alarm, Long>> =
        Lager.moduler(c).filter { it.alarmValg != null }
            .flatMap { m -> kjente(c, m.id) }
            .mapNotNull { a -> ringetid(c, a)?.let { a to it } }
            .sortedBy { it.second }

    /** Uten nett: legg inn ønskede alarmer, avlys de som ikke lenger skal ringe. */
    fun planlegg(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java)
        val aktiv = AlarmTilstand.aktivNokkel
        val onsket = planlagte(c).filter { it.first.nokkel != aktiv }
        val forrige = objekt(c, "planlagt")
        val ny = JSONObject()
        for ((a, t) in onsket) {
            val op = operasjon(c, a.nokkel, PendingIntent.FLAG_UPDATE_CURRENT)!!
            val vis = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE)
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(t, vis), op)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, op) // reserve uten tillatelse
            }
            ny.put(a.nokkel, t)
        }
        forrige.keys().forEach { k ->
            if (!ny.has(k) && k != AlarmTilstand.aktivNokkel) {
                operasjon(c, k, PendingIntent.FLAG_NO_CREATE)?.let { am.cancel(it); it.cancel() }
            }
        }
        lagreObjekt(c, "planlagt", ny)
        rydd(c)
    }

    /** Testalarm om 10 s (uten modul og nett), for å sjekke lyd, låst skjerm og Ikke forstyrr. */
    fun test(c: Context) {
        val am = c.getSystemService(AlarmManager::class.java)
        val t = System.currentTimeMillis() + 10_000L
        val vis = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val op = operasjon(c, TEST, PendingIntent.FLAG_UPDATE_CURRENT)!!
        if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) am.setAlarmClock(AlarmManager.AlarmClockInfo(t, vis), op)
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, op)
    }

    private fun operasjon(c: Context, nokkel: String, flagg: Int): PendingIntent? =
        PendingIntent.getBroadcast(c, 0,
            Intent(c, AlarmMottaker::class.java).setData(Uri.parse("alarm://${Uri.encode(nokkel)}"))
                .putExtra(AlarmTjeneste.NOKKEL, nokkel),
            flagg or PendingIntent.FLAG_IMMUTABLE)

    /** Fjern lokale merker for alarmer som er over. */
    private fun rydd(c: Context) {
        val naa = System.currentTimeMillis()
        val levende = Lager.moduler(c).flatMap { kjente(c, it.id) }.filter { it.stoppKl > naa }.map { it.nokkel }.toSet()
        for (navn in listOf("utsatt", "stoppet")) {
            val o = objekt(c, navn)
            val ut = JSONObject()
            o.keys().forEach { k -> if (k in levende) ut.put(k, o.get(k)) }
            lagreObjekt(c, navn, ut)
        }
    }
}

class AlarmSynk(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        AlarmPlanlegger.synk(applicationContext)
        return Result.success()
    }

    /** Kreves for hastejobb (vekking) på Android < 12; vises bare kort. */
    override suspend fun getForegroundInfo(): androidx.work.ForegroundInfo {
        val nm = applicationContext.getSystemService(android.app.NotificationManager::class.java)
        if (nm.getNotificationChannel("alarm_sjekk") == null) {
            nm.createNotificationChannel(android.app.NotificationChannel("alarm_sjekk", "Alarm: sjekker status",
                android.app.NotificationManager.IMPORTANCE_MIN))
        }
        val n = androidx.core.app.NotificationCompat.Builder(applicationContext, "alarm_sjekk")
            .setSmallIcon(R.drawable.ic_app).setContentTitle("Sjekker alarmer …").build()
        return androidx.work.ForegroundInfo(4713, n)
    }
}

/** Det som vises i AlarmActivity mens en alarm ringer (samme prosess som tjenesten). */
object AlarmTilstand {
    data class Visning(
        val nokkel: String, val tittel: String, val tekst: String,
        val status: String? = null, val ferdig: Boolean = false, val arbeider: Boolean = false,
        val knapp: String? = "Gitt",  // null = ingen handlingsknapp (alarmen har ingen `handling`)
        val utsettMin: Int? = 10,     // null = ingen Utsett-knapp
        val stoppTekst: String = "Stopp",
        val url: String? = null,
    )

    val visning = MutableStateFlow<Visning?>(null)
    @Volatile var aktivNokkel: String? = null
}
