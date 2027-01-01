package no.haalandent.widget

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Oppdatering.startPeriodisk(this)
    }
}

class MainActivity : ComponentActivity() {
    private var moduler by mutableStateOf(listOf<Modul>())
    private var melding by mutableStateOf<String?>(null)
    private var arbeider by mutableStateOf(false)
    private var oppfrisk by mutableStateOf(0) // tegner alarmoppsettet på nytt (tillatelser kan være endret)

    private val varselTillatelse = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { oppfrisk++ }

    private val skann = registerForActivityResult(ScanContract()) { res ->
        res.contents?.let { behandle(Uri.parse(it)) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        moduler = Lager.moduler(this)
        intent?.data?.let { behandle(it) }
        setContent { Tema { Skjerm() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.let { behandle(it) }
    }

    override fun onResume() {
        super.onResume()
        moduler = Lager.moduler(this)
        oppfrisk++
        Oppdatering.hentNaa(this)
        lifecycleScope.launch {
            for (m in Lager.moduler(this@MainActivity)) runCatching { Api.oppdaterTyper(this@MainActivity, m) }
            moduler = Lager.moduler(this@MainActivity)
            AlarmPlanlegger.synk(this@MainActivity)
            Vekk.oppdater(this@MainActivity)
            Vekk.synk(this@MainActivity)
            oppfrisk++
        }
    }

    /** haalandent-widget://legg-til?url=...&kode=wpk_... */
    private fun behandle(uri: Uri) {
        if (uri.scheme != "haalandent-widget" || uri.host != "legg-til") {
            melding = "Ukjent QR-kode."
            return
        }
        val url = uri.getQueryParameter("url")
        val kode = uri.getQueryParameter("kode")
        if (url.isNullOrBlank() || (url != DEMO_URL && kode.isNullOrBlank())) {
            melding = "QR-koden mangler url eller kode."
            return
        }
        arbeider = true
        melding = "Legger til …"
        lifecycleScope.launch {
            melding = try {
                Api.par(this@MainActivity, url, kode ?: "")
                moduler = Lager.moduler(this@MainActivity)
                Oppdatering.hentNaa(this@MainActivity)
                "Lagt til. Legg nå til en widget på hjemskjermen."
            } catch (e: ApiFeil) {
                if (e.status == 401) "Koden er brukt eller utløpt. Lag en ny QR." else "Feil: ${e.message}"
            } catch (e: Exception) {
                "Feil: ${e.message}"
            }
            arbeider = false
        }
    }

    @Composable
    private fun Skjerm() {
        Column(
            modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val alarmVis by AlarmTilstand.visning.collectAsState()
            if (alarmVis?.let { !it.ferdig } == true && AlarmTilstand.aktivNokkel != null) {
                Button(
                    onClick = {
                        startActivity(Intent(this@MainActivity, AlarmActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("⏰ Alarm ringer – åpne") }
            }
            Text("Haalandent widget", style = MaterialTheme.typography.headlineSmall)
            Text("Versjon ${packageManager.getPackageInfo(packageName, 0).versionName}",
                style = MaterialTheme.typography.bodySmall)

            Button(
                onClick = {
                    skann.launch(
                        ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                            .setPrompt("Skann QR fra modulens Mer-side")
                            .setBeepEnabled(false).setOrientationLocked(false)
                    )
                },
                enabled = !arbeider,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Legg til modul (skann QR)") }

            melding?.let { Text(it) }

            Text("Moduler", style = MaterialTheme.typography.titleMedium)
            if (moduler.isEmpty()) Text("Ingen ennå.")
            moduler.forEach { m ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(12.dp).fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(m.tittel, style = MaterialTheme.typography.titleSmall)
                            Text(
                                when {
                                    m.erDemo -> "Innebygd demo, oppdiktede data"
                                    m.tokenKryptert == null -> "${m.url} – tilgang trukket, skann ny QR"
                                    else -> m.url
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        TextButton(onClick = {
                            Lager.fjern(this@MainActivity, m.id)
                            moduler = Lager.moduler(this@MainActivity)
                            Oppdatering.hentNaa(this@MainActivity)
                        }) { Text("Fjern") }
                    }
                }
            }

            // Siste widgetfeil (fra onCompositionError), for feilsøking
            getSharedPreferences("lager", MODE_PRIVATE).getString("siste_widgetfeil", null)?.let { f ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("Siste widgetfeil", style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.error)
                        Text(f, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = {
                            getSharedPreferences("lager", MODE_PRIVATE).edit().remove("siste_widgetfeil").apply()
                            oppfrisk++
                        }) { Text("Fjern") }
                    }
                }
            }

            AlarmOppsett(this@MainActivity, moduler, oppfrisk,
                endret = {
                    moduler = Lager.moduler(this@MainActivity)
                    Vekk.oppdater(this@MainActivity)
                    lifecycleScope.launch { AlarmPlanlegger.synk(this@MainActivity); oppfrisk++ }
                },
                beOmVarsler = { varselTillatelse.launch(android.Manifest.permission.POST_NOTIFICATIONS) })

            Spacer(Modifier.height(8.dp))
            Text(
                "Widget: hold fingeren på hjemskjermen → Widgets → Haalandent widget. " +
                    "Hold inne på widgeten → Innstillinger for å bytte modul eller visning.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(
                onClick = { behandle(Uri.parse("haalandent-widget://legg-til?url=demo")) },
                enabled = !arbeider,
            ) { Text("Legg til demo-modul") }
        }
    }
}

@Composable
fun Tema(innhold: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Surface(modifier = Modifier.fillMaxSize(), content = innhold)
    }
}
