package no.haalandent.widget

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val tidFmt = DateTimeFormatter.ofPattern("HH:mm")
private val dagFmt = DateTimeFormatter.ofPattern("EEE d.M HH:mm", java.util.Locale.forLanguageTag("nb"))

/** Én tillatelse som alarmen trenger: navn, om den er gitt, og hva som åpner innstillingen. */
private data class Krav(val navn: String, val ok: Boolean, val fiks: () -> Unit)

private fun krav(a: Activity, beOmVarsler: () -> Unit): List<Krav> {
    val pakke = Uri.parse("package:${a.packageName}")
    val ut = mutableListOf<Krav>()
    val varsler = if (Build.VERSION.SDK_INT >= 33)
        ContextCompat.checkSelfPermission(a, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    else NotificationManagerCompat.from(a).areNotificationsEnabled()
    ut += Krav("Varsler", varsler) {
        if (Build.VERSION.SDK_INT >= 33) beOmVarsler()
        else a.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, a.packageName))
    }
    if (Build.VERSION.SDK_INT >= 31) {
        ut += Krav("Eksakte alarmer", a.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()) {
            a.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pakke))
        }
    }
    if (Build.VERSION.SDK_INT >= 34) {
        ut += Krav("Fullskjerm på låst skjerm", a.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()) {
            a.startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, pakke))
        }
    }
    ut += Krav("Vis over andre apper (alarmskjerm når telefonen er i bruk)", Settings.canDrawOverlays(a)) {
        a.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pakke))
    }
    ut += Krav("Unntatt batterioptimalisering",
        a.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(a.packageName)) {
        @Suppress("BatteryLife")
        a.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pakke))
    }
    return ut
}

/** Medisinalarm i oppsettet: bryter + person per modul som har /alarmer, tillatelser, planlagte, test. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AlarmOppsett(a: Activity, moduler: List<Modul>, @Suppress("UNUSED_PARAMETER") oppfrisk: Int,
                 endret: () -> Unit, beOmVarsler: () -> Unit) {
    val med = moduler.filter { it.alarmerSpek != null }
    if (med.isEmpty()) return
    Text("Alarmer", style = MaterialTheme.typography.titleMedium)
    med.forEach { m ->
        val spek = m.alarmerSpek!!
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(spek.str("tittel") ?: "Medisinalarm", style = MaterialTheme.typography.titleSmall)
                        Text("${m.tittel} · gjelder denne telefonen", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = m.alarmValg != null, onCheckedChange = { pa ->
                        Lager.settAlarm(a, m.id, if (pa) standardValg(spek) else null)
                        endret()
                    })
                }
                if (m.alarmValg != null) {
                    // Flervalg på første param (person): én /alarmer-spørring per valgt verdi
                    val p = spek.optJSONArray("param")?.optJSONObject(0)
                    if (p != null) {
                        val navn = p.getString("navn")
                        val valgte = m.alarmSporringer.mapNotNull { Uri.parse("x://x?$it").getQueryParameter(navn) }.toSet()
                        Text(p.optString("tittel", navn) + " (velg én eller flere)", style = MaterialTheme.typography.bodySmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            val v = p.optJSONArray("valg")
                            if (v != null) for (j in 0 until v.length()) {
                                val o = v.getJSONObject(j)
                                val verdi = o.getString("verdi")
                                FilterChip(selected = verdi in valgte, onClick = {
                                    val ny = if (verdi in valgte) valgte - verdi else valgte + verdi
                                    // Rekkefølge som i modulens liste
                                    val ordnet = (0 until v.length()).map { v.getJSONObject(it).getString("verdi") }.filter { it in ny }
                                    Lager.settAlarm(a, m.id, if (ordnet.isEmpty()) null
                                        else ordnet.joinToString("\n") { "${Uri.encode(navn)}=${Uri.encode(it)}" })
                                    endret()
                                }, label = { Text(o.optString("tekst", verdi)) })
                            }
                        }
                    }
                }
            }
        }
    }

    if (med.none { it.alarmValg != null }) return

    // Vekking (UnifiedPush via ntfy): alarmer kan ringe straks, ikke bare ved 15-min-hentingen
    med.filter { Vekk.skalHa(it) }.forEach { m ->
        val ep = Vekk.endepunkt(a, m.id)
        val sendt = Vekk.sendt(a, m.id)
        val feil = Vekk.feil(a, m.id)
        val tekst = when {
            !Vekk.harDistributor(a) ->
                "✗ Vekking (${m.tittel}): installer ntfy-appen og sett standardserver til ntfy.haalandent.no"
            feil != null -> "✗ Vekking (${m.tittel}): $feil"
            ep == null -> "… Vekking (${m.tittel}): venter på ntfy"
            ep != sendt -> "… Vekking (${m.tittel}): sender til modulen"
            else -> "✓ Vekking aktiv (${m.tittel}, ${Uri.parse(ep).host})"
        }
        Text(tekst, style = MaterialTheme.typography.bodySmall,
            color = if (tekst.startsWith("✗")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
    }

    // Tillatelser
    val mangler = krav(a, beOmVarsler).filter { !it.ok }
    if (mangler.isEmpty()) {
        Text("✓ Alarmen har tillatelsene den trenger", style = MaterialTheme.typography.bodySmall)
    } else {
        Text("Mangler for at alarmen skal ringe sikkert:", style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error)
        mangler.forEach { k ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("✗ ${k.navn}", modifier = Modifier.weight(1f))
                TextButton(onClick = k.fiks) { Text("Ordne") }
            }
        }
    }

    // Planlagte alarmer og hvorfor noen ikke ringer
    val idag = LocalDate.now()
    val planlagte = AlarmPlanlegger.planlagte(a)
    if (planlagte.isEmpty()) {
        Text("Ingen alarmer planlagt de neste 24 timene.", style = MaterialTheme.typography.bodySmall)
    } else {
        Text("Planlagt:", style = MaterialTheme.typography.bodyMedium)
        planlagte.take(6).forEach { (al, t) ->
            val z = Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault())
            Text("⏰ ${z.format(if (z.toLocalDate() == idag) tidFmt else dagFmt)}  ${al.tittel}",
                style = MaterialTheme.typography.bodySmall)
        }
    }
    val grunner = moduler.filter { it.alarmValg != null }.flatMap { AlarmPlanlegger.kjente(a, it.id) }
        .filter { !it.ring && it.venter && it.grunn != null }.map { it.grunn!! }.distinct()
    grunner.take(2).forEach {
        Text("Ringer ikke: $it", style = MaterialTheme.typography.bodySmall)
    }
    OutlinedButton(onClick = { AlarmPlanlegger.test(a) }) { Text("Testalarm om 10 s") }
}

private fun standardValg(spek: org.json.JSONObject): String {
    val param = spek.optJSONArray("param") ?: return ""
    return (0 until param.length()).mapNotNull { i ->
        val p = param.getJSONObject(i)
        val forste = p.optJSONArray("valg")?.optJSONObject(0)?.optString("verdi") ?: return@mapNotNull null
        "${Uri.encode(p.getString("navn"))}=${Uri.encode(forste)}"
    }.joinToString("&")
}
