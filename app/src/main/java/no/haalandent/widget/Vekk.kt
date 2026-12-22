package no.haalandent.widget

import android.app.Activity
import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage
import java.util.concurrent.TimeUnit

/**
 * Vekking (kjoreregler 9, «Alarmer → vekk»): moduler med `alarmer.vekk = true` kan vekke appen
 * via UnifiedPush (ntfy-appen som distributør, server ntfy.haalandent.no). Én UnifiedPush-instans
 * per modul (instans = modulens id), bare når alarmbryteren er på. Meldingen har ingen data:
 * appen henter /alarmer straks og planlegger som vanlig. 15-min-hentingen er reserve.
 *
 * Lokalt per modul: «onsket_<id>» = endepunkt fra distributøren, «sendt_<id>» = det modulen har fått.
 * VekkSynk sender PUT/DELETE /vekk til de stemmer.
 */
object Vekk {
    private fun p(c: Context) = c.getSharedPreferences("vekk", Context.MODE_PRIVATE)

    fun skalHa(m: Modul) = m.alarmValg != null && m.alarmerSpek?.optBoolean("vekk") == true

    fun endepunkt(c: Context, id: String): String? = p(c).getString("onsket_$id", null)
    fun sendt(c: Context, id: String): String? = p(c).getString("sendt_$id", null)
    fun feil(c: Context, id: String): String? = p(c).getString("feil_$id", null)

    fun harDistributor(c: Context) = UnifiedPush.getDistributors(c).isNotEmpty()

    internal fun settEndepunkt(c: Context, id: String, url: String?) {
        p(c).edit().apply { if (url == null) remove("onsket_$id") else putString("onsket_$id", url) }
            .remove("feil_$id").apply()
        synk(c)
    }

    internal fun settSendt(c: Context, id: String, url: String?) =
        p(c).edit().apply { if (url == null) remove("sendt_$id") else putString("sendt_$id", url) }.apply()

    internal fun settFeil(c: Context, id: String, tekst: String) = p(c).edit().putString("feil_$id", tekst).apply()

    /** Kalles fra appen (aktivitet trengs første gang for å velge distributør). */
    fun oppdater(a: Activity) {
        val moduler = Lager.moduler(a)
        val trengs = moduler.filter { skalHa(it) }
        for (m in moduler) {
            if (!skalHa(m) && (endepunkt(a, m.id) != null || sendt(a, m.id) != null)) {
                runCatching { UnifiedPush.unregister(a, m.id) }
                settEndepunkt(a, m.id, null)
            }
        }
        if (trengs.isEmpty()) return
        UnifiedPush.tryUseCurrentOrDefaultDistributor(a) { ok ->
            for (m in trengs) {
                if (ok) UnifiedPush.register(a, m.id)
                else settFeil(a, m.id, "Mangler ntfy-appen (UnifiedPush-distributør)")
            }
        }
        // Moduler som er fjernet: rydd lokale nøkler
        val ider = moduler.map { it.id }.toSet()
        p(a).all.keys.map { it.substringAfter("_") }.filter { it !in ider }.toSet().forEach { id ->
            runCatching { UnifiedPush.unregister(a, id) }
            p(a).edit().remove("onsket_$id").remove("sendt_$id").remove("feil_$id").apply()
        }
    }

    /** Send PUT/DELETE /vekk når ønsket og sendt endepunkt ikke stemmer. Prøver igjen ved feil. */
    fun synk(c: Context) {
        WorkManager.getInstance(c).enqueueUniqueWork("vekk_synk", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<VekkSynk>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build())
    }
}

class VekkSynk(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        val c = applicationContext
        var feilet = false
        for (m in Lager.moduler(c)) {
            val onsket = if (Vekk.skalHa(m)) Vekk.endepunkt(c, m.id) else null
            val sendt = Vekk.sendt(c, m.id)
            if (onsket == sendt) continue
            try {
                if (onsket != null) Api.vekkSett(c, m, onsket) else Api.vekkFjern(c, m)
                Vekk.settSendt(c, m.id, onsket)
            } catch (e: ApiFeil) {
                if (e.status == 404 && onsket == null) Vekk.settSendt(c, m.id, null) // modulen kan ikke vekke
                else { Vekk.settFeil(c, m.id, "Modulen: ${e.message}"); feilet = true }
            } catch (e: Exception) {
                Vekk.settFeil(c, m.id, "Nett: ${e.message}"); feilet = true
            }
        }
        // Moduler som er fjernet fra appen: ingenting å sende (tokenet er borte); modulen rydder ved trekk
        return if (feilet) Result.retry() else Result.success()
    }
}

/** UnifiedPush-mottaker. Instans = modulens id. */
class VekkTjeneste : PushService() {
    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        Vekk.settEndepunkt(this, instance, endpoint.url)
    }

    override fun onMessage(message: PushMessage, instance: String) {
        // Innholdet brukes ikke (kontrakten: ingen data i meldingen). Hent /alarmer straks.
        AlarmPlanlegger.synkStraks(this)
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        Vekk.settFeil(this, instance, "Registrering feilet: $reason")
    }

    override fun onUnregistered(instance: String) {
        Vekk.settEndepunkt(this, instance, null)
    }
}
