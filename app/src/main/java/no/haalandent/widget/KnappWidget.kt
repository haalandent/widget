package no.haalandent.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.Preferences
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.background
import androidx.glance.currentState
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import org.json.JSONObject

class KnappWidgetMottaker : GlanceAppWidgetReceiver() {
    override val glanceAppWidget = KnappWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        Oppdatering.startPeriodisk(context)
    }
}

// Alltid mørkt og dempet (brukes om natta)
private val bakgrunn = Color(0xFF111316)
private val knappFarge = Color(0xFF23272E)
private val hovedFarge = Color(0xFF2C3A52)
private val tekst = ColorProvider(Color(0xFFD8DCE2))
private val svak = ColorProvider(Color(0xFF8A929C))

internal val knappKey = ActionParameters.Key<String>("knapp")
private const val VENTER_MAKS_MS = 30_000L

/** Form=knapper: status, inntil 4 linjer og 1–3 knapper som sender /handling uten å åpne noe. */
class KnappWidget : GlanceAppWidget() {
    override val stateDefinition = TrygtLager
    override val sizeMode = SizeMode.Exact

    override fun onCompositionError(context: Context, glanceId: GlanceId, appWidgetId: Int, throwable: Throwable) {
        visWidgetFeil(context, appWidgetId, "Knapper", throwable)
    }

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val appWidgetId = GlanceAppWidgetManager(context).getAppWidgetId(id)
        val oppsett = Intent(context, KonfigActivity::class.java)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            .setData(Uri.parse("widget://oppsett/$appWidgetId"))
        provideContent { KnappInnhold(currentState(), oppsett) }
    }
}

/** Knapp-id som venter på svar, eller null (eldre enn 30 s regnes som avbrutt). */
internal fun venter(p: Preferences): String? {
    val v = p[N.venter] ?: return null
    val id = v.substringBeforeLast("|")
    val t = v.substringAfterLast("|").toLongOrNull() ?: return null
    return if (System.currentTimeMillis() - t < VENTER_MAKS_MS) id else null
}

@Composable
private fun KnappInnhold(p: Preferences, oppsett: Intent) {
    Column(
        modifier = GlanceModifier.fillMaxSize().cornerRadius(16.dp).background(bakgrunn).padding(10.dp)
    ) {
        if (p[N.modul] == null) {
            Text("Trykk for å sette opp",
                modifier = GlanceModifier.fillMaxSize().clickable(actionStartActivity(oppsett)),
                style = TextStyle(color = tekst, fontSize = 14.sp))
            return@Column
        }
        val data = p[N.data]?.let { runCatching { JSONObject(it) }.getOrNull() }
        val feil = p[N.feil]
        if (data == null) {
            Text(feil ?: "Henter …", style = TextStyle(color = svak, fontSize = 13.sp),
                modifier = GlanceModifier.fillMaxSize().clickable(
                    if (feil != null && feil.contains("på nytt")) actionStartActivity(oppsett)
                    else actionRunCallback<Oppfrisk>()))
            return@Column
        }
        val url = data.str("url")
        val aapne = if (url != null) GlanceModifier.clickable(visUrl(url)) else GlanceModifier

        val status = data.optJSONObject("status")
        val linjer = data.optJSONArray("linjer")
        val melding = feil ?: p[N.melding]
        // Lav widget: tittel og undertekst i én liten linje under status, ingen linjer, lave knapper på én rad
        val kompakt = LocalSize.current.height < 150.dp

        // Knapper: hoved stor og alene, de andre på én rad eller stablet
        val alle = data.optJSONArray("knapper")
        val knapper = if (alle == null) emptyList()
            else (0 until minOf(3, alle.length())).mapNotNull { alle.optJSONObject(it) }
        val hoved = knapper.firstOrNull { it.optBoolean("hoved") }
        val andre = knapper.filter { it !== hoved }
        val stabel = if (kompakt) null else stable(andre, hoved != null, linjer?.length() ?: 0, melding != null,
            status?.str("undertekst") != null)
        val visLinjer = stabel?.linjer ?: true
        val visUnder = stabel?.undertekst ?: true

        if (kompakt) {
            Row(modifier = aapne.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                status?.str("ikon")?.let {
                    Text(it, style = TextStyle(fontSize = 20.sp))
                    Spacer(GlanceModifier.width(6.dp))
                }
                Column(modifier = GlanceModifier.defaultWeight()) {
                    Text(status?.str("tekst") ?: "",
                        style = TextStyle(color = tekst, fontSize = 16.sp, fontWeight = FontWeight.Bold), maxLines = 1)
                    Text(melding ?: listOfNotNull(data.str("tittel"), status?.str("undertekst")).joinToString(" · "),
                        style = TextStyle(color = if (melding != null) tekst else svak, fontSize = 11.sp), maxLines = 1)
                }
                OppfriskKnapp(p, svak)
            }
        } else {
            // Tittel (skiller flere widgets av samme type) + ↻
            Row(modifier = GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(data.optString("tittel"), modifier = aapne.defaultWeight(),
                    style = TextStyle(color = svak, fontSize = 11.sp), maxLines = 1)
                OppfriskKnapp(p, svak)
            }

            // Status
            Row(modifier = aapne.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                status?.str("ikon")?.let {
                    Text(it, style = TextStyle(fontSize = if (visUnder) 26.sp else 20.sp))
                    Spacer(GlanceModifier.width(8.dp))
                }
                Column(modifier = GlanceModifier.defaultWeight()) {
                    Text(status?.str("tekst") ?: "",
                        style = TextStyle(color = tekst, fontSize = 18.sp, fontWeight = FontWeight.Bold),
                        maxLines = 1)
                    if (visUnder) status?.str("undertekst")?.let {
                        Text(it, style = TextStyle(color = svak, fontSize = 13.sp), maxLines = 1)
                    }
                }
            }

            // Linjer og melding
            if (linjer != null && visLinjer) for (i in 0 until minOf(4, linjer.length())) {
                linjer.optJSONObject(i)?.str("tekst")?.let {
                    Text(it, style = TextStyle(color = svak, fontSize = 12.sp), maxLines = 1)
                }
            }
            if (melding != null) {
                Text(melding, style = TextStyle(color = tekst, fontSize = 12.sp), maxLines = if (stabel?.tett == true) 1 else 2)
            }
        }

        Spacer(GlanceModifier.defaultWeight())

        val opptatt = venter(p)
        if (kompakt) {
            // Alle knapper på én rad, hoved først
            Row(modifier = GlanceModifier.fillMaxWidth()) {
                listOfNotNull(hoved).plus(andre).forEachIndexed { i, k ->
                    if (i > 0) Spacer(GlanceModifier.width(6.dp))
                    Knapp(k, opptatt, stor = k === hoved, modifier = GlanceModifier.defaultWeight(), hoyde = 40.dp)
                }
            }
            return@Column
        }
        if (hoved != null) {
            Knapp(hoved, opptatt, stor = true, modifier = GlanceModifier.fillMaxWidth())
            if (andre.isNotEmpty()) Spacer(GlanceModifier.height(6.dp))
        }
        if (andre.isNotEmpty()) {
            if (stabel != null) {
                // Smal widget: én knapp per linje, så teksten får plass
                andre.forEachIndexed { i, k ->
                    if (i > 0) Spacer(GlanceModifier.height(stabel.mellom.dp))
                    Knapp(k, opptatt, stor = hoved == null, modifier = GlanceModifier.fillMaxWidth(), hoyde = stabel.hoyde.dp)
                }
            } else {
                Row(modifier = GlanceModifier.fillMaxWidth()) {
                    andre.forEachIndexed { i, k ->
                        if (i > 0) Spacer(GlanceModifier.width(6.dp))
                        Knapp(k, opptatt, stor = hoved == null, modifier = GlanceModifier.defaultWeight())
                    }
                }
            }
        }
    }
}

/** Stablede knapper: høyde/mellomrom, og om linjer og undertekst får plass. */
private data class Stabel(val hoyde: Float, val mellom: Float, val linjer: Boolean, val undertekst: Boolean,
                          val tett: Boolean)

/**
 * Stable knappene over hverandre når teksten ikke får plass side om side. Prøver først med linjer og
 * undertekst (44 dp knapper), så uten linjer, så tett (40 dp, uten undertekst, mindre ikon). Får de
 * ikke plass selv da, blir de liggende på én rad. 2×2 er ca. 176×204 dp.
 * Anslag: ~8,5 dp per tegn; tittel 16, status 42 (28 uten undertekst), linje 15, melding 30/15 dp.
 */
@Composable
private fun stable(andre: List<JSONObject>, harHoved: Boolean, linjer: Int, harMelding: Boolean,
                   harUnder: Boolean): Stabel? {
    if (andre.size < 2) return null
    val str = LocalSize.current
    val bredde = str.width.value - 20f
    val perKnapp = (bredde - 6f * (andre.size - 1)) / andre.size
    val plass = ((perKnapp - 16f) / 8.5f).toInt()
    val forLang = andre.any { k -> listOfNotNull(k.str("ikon"), k.optString("tittel")).joinToString(" ").length > plass }
    if (!forLang) return null
    val tilgjengelig = str.height.value - 20f
    val hoved = if (harHoved) 62f else 0f
    fun trengs(status: Float, l: Int, mld: Float, h: Float, g: Float) =
        16f + status + 15f * minOf(4, l) + (if (harMelding) mld else 0f) + hoved + andre.size * (h + g) - g
    val statusFull = if (harUnder) 42f else 34f
    return when {
        trengs(statusFull, linjer, 30f, 44f, 6f) <= tilgjengelig -> Stabel(44f, 6f, true, true, false)
        trengs(statusFull, 0, 30f, 44f, 6f) <= tilgjengelig -> Stabel(44f, 6f, false, true, false)
        trengs(28f, 0, 15f, 40f, 4f) <= tilgjengelig -> Stabel(40f, 4f, false, false, true)
        else -> null
    }
}

@Composable
private fun Knapp(k: JSONObject, opptatt: String?, stor: Boolean, modifier: GlanceModifier,
                  hoyde: androidx.compose.ui.unit.Dp? = null) {
    val id = k.optString("id")
    val denne = opptatt == id
    val etikett = if (denne) "Registrerer …"
        else listOfNotNull(k.str("ikon"), k.optString("tittel")).joinToString(" ")
    var m = modifier.height(hoyde ?: if (stor) 56.dp else 44.dp).cornerRadius(12.dp)
        .background(if (stor) hovedFarge else knappFarge)
    if (opptatt == null) m = m.clickable(actionRunCallback<TrykkKnapp>(actionParametersOf(knappKey to id)))
    Box(modifier = m, contentAlignment = Alignment.Center) {
        Text(etikett, maxLines = 1, style = TextStyle(
            color = if (opptatt != null && !denne) svak else tekst,
            fontSize = if (stor) 17.sp else 14.sp, fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center))
    }
}

class TrykkKnapp : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val knapp = parameters[knappKey] ?: return
        val p = les(context, glanceId)
        if (venter(p) != null) return // et kall pågår allerede
        val modul = Lager.modul(context, p[N.modul]) ?: return
        // Bekreft straks
        endre(context, glanceId) {
            it[N.venter] = "$knapp|${System.currentTimeMillis()}"
            it.remove(N.melding)
        }
        widgetFor(context, glanceId).update(context, glanceId)
        val melding = try {
            Api.handling(context, modul, knapp).optString("melding").takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            endre(context, glanceId) {
                it.remove(N.venter)
                it[N.feil] = e.message ?: "Feil"
            }
            widgetFor(context, glanceId).update(context, glanceId)
            return
        }
        endre(context, glanceId) {
            it.remove(N.venter)
            if (melding != null) it[N.melding] = melding else it.remove(N.melding)
        }
        Oppdatering.hentWidget(context, glanceId, beholdMelding = true)
        Oppdatering.planlegg(context) // neste henting ved gyldig_til (f.eks. når «Angre» forsvinner)
        AlarmPlanlegger.synkSnart(context) // f.eks. «Lagt» kan flytte ring_kl, «💊» fjerner alarmen
    }
}
