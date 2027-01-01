package no.haalandent.widget

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** Fullskjerm når alarmen ringer, også på låst skjerm. Knappene styrer AlarmTjeneste. */
class AlarmActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Tilbake lukker ikke skjermen mens den ringer (hjem/nødanrop virker som vanlig; ingen skjermfesting)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val v = AlarmTilstand.visning.value
                if (v == null || v.ferdig) finish()
            }
        })
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) { Skjerm() }
        }
    }

    private fun apne(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
    }

    private fun send(action: String) =
        startService(Intent(this, AlarmTjeneste::class.java).setAction(action))

    @Composable
    private fun Skjerm() {
        val v by AlarmTilstand.visning.collectAsState()
        val vis = v
        LaunchedEffect(vis?.ferdig, vis == null) {
            if (vis == null) { delay(1_500); if (AlarmTilstand.visning.value == null) finish() }
            if (vis?.ferdig == true) { delay(2_500); AlarmTilstand.visning.value = null; finish() }
        }
        Column(
            modifier = Modifier.fillMaxSize().background(Color(0xFF0E1116)).safeDrawingPadding().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text("⏰", fontSize = 56.sp)
            Spacer(Modifier.height(16.dp))
            val url = vis?.url
            Column(horizontalAlignment = Alignment.CenterHorizontally,
                modifier = if (url != null) Modifier.clickable { apne(url) } else Modifier) {
                Text(vis?.tittel ?: "Alarm", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center)
                if (!vis?.tekst.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(vis!!.tekst, color = Color(0xFFB8C0CC), fontSize = 18.sp, textAlign = TextAlign.Center)
                }
                if (url != null) {
                    Spacer(Modifier.height(8.dp))
                    Text("Åpne ↗", color = Color(0xFF7FB8FF), fontSize = 16.sp,
                        textDecoration = TextDecoration.Underline)
                }
            }
            vis?.status?.let {
                Spacer(Modifier.height(12.dp))
                Text(it, color = Color(0xFFFFC069), fontSize = 18.sp, fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(40.dp))
            val aktiv = vis != null && !vis.ferdig && !vis.arbeider
            val form = RoundedCornerShape(18.dp)
            val knapp = vis?.knapp
            if (knapp != null) {
                Button(onClick = { send(AlarmTjeneste.GITT) }, enabled = aktiv, shape = form,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D4F)),
                    modifier = Modifier.fillMaxWidth().height(72.dp)) {
                    Text(knapp, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(14.dp))
            }
            vis?.utsettMin?.let { min ->
                OutlinedButton(onClick = { send(AlarmTjeneste.UTSETT) }, enabled = aktiv, shape = form,
                    modifier = Modifier.fillMaxWidth().height(60.dp)) {
                    Text("Utsett $min min", fontSize = 20.sp, color = Color.White)
                }
                Spacer(Modifier.height(14.dp))
            }
            OutlinedButton(onClick = { send(AlarmTjeneste.STOPP) }, enabled = aktiv, shape = form,
                modifier = Modifier.fillMaxWidth().height(60.dp)) {
                Text(vis?.stoppTekst ?: "Stopp", fontSize = 20.sp, color = Color.White, textAlign = TextAlign.Center)
            }
        }
    }
}
