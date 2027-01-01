package no.haalandent.widget

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Utløst av AlarmManager: start tjenesten (alarm-unntaket tillater forgrunnstjeneste herfra). */
class AlarmMottaker : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        val nokkel = intent.getStringExtra(AlarmTjeneste.NOKKEL) ?: return
        ContextCompat.startForegroundService(c,
            Intent(c, AlarmTjeneste::class.java).setAction(AlarmTjeneste.START).putExtra(AlarmTjeneste.NOKKEL, nokkel))
    }
}

/** Omstart, ny tid/tidssone, ny appversjon: planlegg fra cache straks, og hent på nytt. */
class OppstartMottaker : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        AlarmPlanlegger.planlegg(c)
        AlarmPlanlegger.synkSnart(c)
        Oppdatering.startPeriodisk(c)
    }
}

/**
 * Ringer som klokke-appen: alarmlyd (USAGE_ALARM) i loop + vibrering, fullskjerm på låst skjerm.
 * Sjekker /alarmer rett før (5 s) og hvert 30. s; gitt et annet sted -> stopper med «Registrert».
 * Ubesvart i 5 min -> utsetter `utsett_min` (standard 10) til stopp_kl.
 * `utsett_min: null` -> ingen utsetting: ringer til den er kvittert (her eller et annet sted) eller stopp_kl.
 */
class AlarmTjeneste : Service() {
    companion object {
        const val NOKKEL = "nokkel"
        const val START = "start"
        const val GITT = "gitt"
        const val UTSETT = "utsett"
        const val STOPP = "stopp"
        const val VIS = "vis"            // varselet er sveipet bort: vis det igjen
        private const val KANAL = "alarm"
        private const val KANAL_SJEKK = "alarm_sjekk"
        private const val VARSEL = 4711        // stille, mens status sjekkes
        private const val VARSEL_ALARM = 4712  // nytt varsel med fullskjerm (utløses bare ved første visning)
        private const val RINGETID_MS = 5 * 60_000L     // ubesvart så lenge -> automatisk utsetting
        private const val NESTE_MS = 2 * 60_000L        // alarm nr. 2 mens en annen ringer
        private const val MAKS_RING_MS = 12 * 60 * 60_000L  // vekelås-tak når den ringer uten utsetting
        private const val SJEKK_MS = 30_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var jobb: Job? = null
    private var spiller: MediaPlayer? = null
    private var tone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private var vekk: PowerManager.WakeLock? = null
    private var alarm: Alarm? = null
    private var nokkel: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = intent?.getStringExtra(NOKKEL)
        when (intent?.action) {
            START -> if (n != null) start(n)
            GITT -> gitt()
            UTSETT -> utsett()
            STOPP -> stopp()
            VIS -> visIgjen()
        }
        return START_NOT_STICKY
    }

    private fun start(n: String) {
        if (nokkel != null && nokkel != n) {
            // Ringer allerede for en annen: ta denne om 2 min
            AlarmPlanlegger.utsett(this, n, System.currentTimeMillis() + NESTE_MS)
            AlarmPlanlegger.planlegg(this)
            return
        }
        if (nokkel == n) return
        nokkel = n
        AlarmTilstand.aktivNokkel = n
        val kjent = if (n == AlarmPlanlegger.TEST) null else AlarmPlanlegger.finn(this, n)
        val tittel = if (n == AlarmPlanlegger.TEST) "Testalarm" else kjent?.tittel ?: "Alarm"
        val tekst = if (n == AlarmPlanlegger.TEST) "Slik høres og ser alarmen ut." else kjent?.tekst ?: ""
        alarm = kjent
        lagKanal()
        // Må være i forgrunnen innen få sekunder: vis varsel straks, sjekk status etterpå
        ServiceCompat.startForeground(this, VARSEL, stilleVarsel(),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
        vekk = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "haalandent:alarm").apply { setReferenceCounted(false); acquire(RINGETID_MS + 60_000L) }
        // (forlenges i ringLokke når alarmen ikke har utsetting)

        jobb = scope.launch {
            var status: String? = null
            if (n != AlarmPlanlegger.TEST) {
                when (val s = sjekk(5_000)) {
                    Sjekk.Ferdig -> { avslutt(); return@launch }
                    Sjekk.Feil -> status = "Kunne ikke sjekke status"
                    is Sjekk.Venter -> alarm = s.alarm
                }
            }
            val a = alarm
            val vTittel = a?.tittel ?: tittel
            val vTekst = a?.tekst ?: tekst
            val test = n == AlarmPlanlegger.TEST
            AlarmTilstand.visning.value = AlarmTilstand.Visning(n, vTittel, vTekst, status,
                knapp = if (test || a?.handling == null) null else a?.knapp ?: "Gitt",
                utsettMin = if (test || a == null) 10 else a.utsettMin,
                stoppTekst = a?.stoppTekst ?: "Stopp",
                url = a?.url)
            ServiceCompat.startForeground(this@AlarmTjeneste, VARSEL_ALARM, varsel(vTittel, vTekst, status),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
            getSystemService(NotificationManager::class.java).cancel(VARSEL)
            ring()
            visSkjerm()
            ringLokke(n)
        }
    }

    /**
     * Med «Vis over andre apper» kan alarmskjermen startes herfra også når telefonen er i bruk
     * (fullskjerm-varselet blir bare et lite varsel da). Uten tillatelsen: bare varselet, som før.
     */
    private fun visSkjerm() {
        if (!Settings.canDrawOverlays(this)) return
        runCatching {
            startActivity(Intent(this, AlarmActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION))
        }
    }

    /** Android 14+: ongoing-varsel kan sveipes bort når telefonen er låst opp. Sveip gjør ingenting annet. */
    private fun visIgjen() {
        if (nokkel == null) return
        val v = AlarmTilstand.visning.value ?: return
        if (v.ferdig) return
        getSystemService(NotificationManager::class.java).notify(VARSEL_ALARM, varsel(v.tittel, v.tekst, v.status))
    }

    /** Ringer i 5 min (eller til stopp_kl uten utsetting), sjekker status hvert 30. s. */
    private suspend fun ringLokke(n: String) {
        val utsettMin = AlarmTilstand.visning.value?.utsettMin
        val slutt = if (utsettMin != null || n == AlarmPlanlegger.TEST) System.currentTimeMillis() + RINGETID_MS
            else alarm?.stoppKl ?: (System.currentTimeMillis() + RINGETID_MS)
        if (utsettMin == null) runCatching {
            vekk?.acquire((slutt - System.currentTimeMillis() + 60_000L).coerceIn(60_000L, MAKS_RING_MS))
        }
        while (System.currentTimeMillis() < slutt) {
            delay(minOf(SJEKK_MS, (slutt - System.currentTimeMillis()).coerceAtLeast(1_000L)))
            if (n != AlarmPlanlegger.TEST && sjekk(10_000) == Sjekk.Ferdig) {
                stille()
                AlarmTilstand.visning.value = AlarmTilstand.visning.value?.copy(status = "Registrert", ferdig = true)
                delay(3_000)
                avslutt()
                return
            }
        }
        if (utsettMin != null) utsett(automatisk = true)
        else {
            AlarmTilstand.visning.value = AlarmTilstand.visning.value?.copy(status = "Sluttet å ringe", ferdig = true)
            avslutt()
        }
    }

    private sealed class Sjekk {
        object Ferdig : Sjekk()          // gitt, ikke lenger ring, eller borte
        object Feil : Sjekk()            // nett/tjener: ring likevel
        data class Venter(val alarm: Alarm) : Sjekk()
    }

    private suspend fun sjekk(tidsfrist: Int): Sjekk {
        val n = nokkel ?: return Sjekk.Ferdig
        val modulId = n.substringBefore("|")
        val m = Lager.modul(this, modulId) ?: return Sjekk.Ferdig
        if (m.alarmValg == null) return Sjekk.Ferdig
        val svar = runCatching { Api.alarmerAlle(this, m, tidsfrist) }.getOrNull() ?: return Sjekk.Feil
        getSharedPreferences("alarm", MODE_PRIVATE).edit().putString("svar_$modulId", svar.toString()).apply()
        val a = Alarm.liste(modulId, svar).firstOrNull { it.nokkel == n } ?: return Sjekk.Ferdig
        return if (!a.venter || !a.ring) Sjekk.Ferdig else Sjekk.Venter(a)
    }

    private fun gitt() {
        val n = nokkel ?: return
        if (n == AlarmPlanlegger.TEST) { avslutt(); return }
        stille()
        jobb?.cancel()
        AlarmTilstand.visning.value = AlarmTilstand.visning.value?.copy(arbeider = true, status = "Registrerer …")
        jobb = scope.launch {
            val m = Lager.modul(this@AlarmTjeneste, n.substringBefore("|"))
            val handling = alarm?.handling
            val melding = try {
                if (m == null || handling == null) throw IllegalStateException("Mangler handling")
                Api.handling(this@AlarmTjeneste, m, handling).optString("melding").ifBlank { "Registrert" }
            } catch (e: Exception) {
                val min = AlarmTilstand.visning.value?.utsettMin
                val feil = "Feil: ${e.message ?: "ukjent"}"
                if (min == null) {
                    // Ingen utsetting: ring videre, så den kan prøves igjen
                    AlarmTilstand.visning.value = AlarmTilstand.visning.value?.copy(
                        arbeider = false, status = "$feil – prøv igjen")
                    ring()
                    ringLokke(n)
                    return@launch
                }
                // Ikke registrert: ring igjen senere, så den ikke blir glemt
                AlarmTilstand.visning.value = AlarmTilstand.visning.value?.copy(
                    arbeider = false, status = "$feil – ringer igjen om $min min")
                delay(4_000)
                utsett(automatisk = true)
                return@launch
            }
            AlarmTilstand.visning.value = AlarmTilstand.visning.value?.copy(arbeider = false, status = melding, ferdig = true)
            Oppdatering.hentNaa(this@AlarmTjeneste) // widgets (f.eks. medisinknappen) oppdateres
            delay(2_500)
            avslutt()
        }
    }

    private fun utsett(automatisk: Boolean = false) {
        val n = nokkel ?: return
        val min = AlarmTilstand.visning.value?.utsettMin ?: return  // alarmen har ikke utsetting
        jobb?.cancel()
        stille()
        if (n != AlarmPlanlegger.TEST) {
            val til = System.currentTimeMillis() + min * 60_000L
            AlarmPlanlegger.utsett(this, n, til)
        }
        AlarmTilstand.visning.value = AlarmTilstand.visning.value?.copy(
            status = if (automatisk) "Ubesvart – ringer igjen om $min min" else "Utsatt $min min", ferdig = true)
        avslutt()
    }

    private fun stopp() {
        val n = nokkel ?: return
        jobb?.cancel()
        if (n != AlarmPlanlegger.TEST) AlarmPlanlegger.stopp(this, n)
        AlarmTilstand.visning.value = AlarmTilstand.visning.value?.copy(status = "Stoppet", ferdig = true)
        avslutt()
    }

    private fun ring() {
        val uri: Uri = RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        val attr = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        try {
            spiller = MediaPlayer().apply {
                setAudioAttributes(attr)
                setDataSource(this@AlarmTjeneste, uri)
                isLooping = true
                prepare()
                start()
            }
        } catch (e: Exception) {
            tone = RingtoneManager.getRingtone(this, uri)?.apply {
                audioAttributes = attr
                if (Build.VERSION.SDK_INT >= 28) isLooping = true
                play()
            }
        }
        vibrator = if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java).defaultVibrator
            else @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
        @Suppress("DEPRECATION")
        vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 600), 0), attr)
    }

    private fun stille() {
        runCatching { spiller?.stop() }
        spiller?.release(); spiller = null
        tone?.stop(); tone = null
        vibrator?.cancel(); vibrator = null
    }

    private fun avslutt() {
        stille()
        AlarmTilstand.aktivNokkel = null
        nokkel = null
        if (AlarmTilstand.visning.value?.ferdig != true) AlarmTilstand.visning.value = null
        runCatching { vekk?.release() }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).apply { cancel(VARSEL); cancel(VARSEL_ALARM) }
        stopSelf()
        AlarmPlanlegger.planlegg(this)
        AlarmPlanlegger.synkSnart(this)
    }

    override fun onDestroy() {
        stille()
        AlarmTilstand.aktivNokkel = null
        scope.cancel()
        super.onDestroy()
    }

    private fun lagKanal() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(KANAL_SJEKK) == null) {
            nm.createNotificationChannel(NotificationChannel(KANAL_SJEKK, "Alarm: sjekker status",
                NotificationManager.IMPORTANCE_MIN).apply { setSound(null, null) })
        }
        if (nm.getNotificationChannel(KANAL) != null) return
        nm.createNotificationChannel(NotificationChannel(KANAL, "Alarmer", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Alarmer som ringer til de er besvart"
            setSound(null, null) // lyden spilles av tjenesten (alarmstrøm)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        })
    }

    private fun handling(action: String, kode: Int) = PendingIntent.getService(this, kode,
        Intent(this, AlarmTjeneste::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Kort, stille varsel mens status sjekkes (ingen fullskjerm før vi vet at den skal ringe). */
    private fun stilleVarsel(): Notification = NotificationCompat.Builder(this, KANAL_SJEKK)
        .setSmallIcon(R.drawable.ic_app).setContentTitle("Sjekker alarm …")
        .setPriority(NotificationCompat.PRIORITY_MIN).setOngoing(true).build()

    private fun varsel(tittel: String, tekst: String, status: String?): Notification {
        val vis = AlarmTilstand.visning.value
        val fullskjerm = PendingIntent.getActivity(this, 1, Intent(this, AlarmActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // Med url: trykk på varselteksten åpner den (f.eks. for å skrive kommentar); ellers alarmskjermen
        val trykk = vis?.url?.let {
            PendingIntent.getActivity(this, 2, Intent(Intent.ACTION_VIEW, Uri.parse(it))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        } ?: fullskjerm
        val b = NotificationCompat.Builder(this, KANAL)
            .setSmallIcon(R.drawable.ic_app)
            .setContentTitle(tittel)
            .setContentText(listOfNotNull(tekst.ifBlank { null }, status).joinToString(" · "))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setFullScreenIntent(fullskjerm, true)
            .setContentIntent(trykk)
            .setDeleteIntent(handling(VIS, 13))
        vis?.knapp?.let { b.addAction(0, it, handling(GITT, 10)) }
        vis?.utsettMin?.let { b.addAction(0, "Utsett $it min", handling(UTSETT, 11)) }
        b.addAction(0, vis?.stoppTekst ?: "Stopp", handling(STOPP, 12))
        return b.build()
    }
}
