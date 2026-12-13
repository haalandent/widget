package no.haalandent.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.Preferences
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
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
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

class MaanedWidgetMottaker : GlanceAppWidgetReceiver() {
    override val glanceAppWidget = MaanedWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        Oppdatering.startPeriodisk(context)
    }
}

/**
 * Månedskalender for form=maned, etter mønster av Samsung Kalender: uker med felt der
 * flerdagers oppføringer er sammenhengende stolper og enkeltoppføringer avkortede linjer,
 * «+N» når dagen er full. Uten `oppforinger` (eldre moduler): prikker som før.
 * Trykk på en dag åpner DagActivity; ‹ › og «I dag» blar (?maned=).
 */
class MaanedWidget : GlanceAppWidget() {
    override val stateDefinition = PreferencesGlanceStateDefinition

    override fun onCompositionError(context: Context, glanceId: GlanceId, appWidgetId: Int, throwable: Throwable) {
        visWidgetFeil(context, appWidgetId, "Måned", throwable)
    }
    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val appWidgetId = GlanceAppWidgetManager(context).getAppWidgetId(id)
        provideContent {
            GlanceTheme {
                MaanedInnhold(context, currentState(), appWidgetId)
            }
        }
    }
}

private val linjeFarge = androidx.glance.color.ColorProvider(
    day = Color(0xFFC9CED6), night = Color(0xFF3A3F47))
private val ukedager = listOf("M", "T", "O", "T", "F", "L", "S")
private val maanedNavn = DateTimeFormatter.ofPattern("LLLL yyyy", Locale.forLanguageTag("nb"))
private val deltaKey = ActionParameters.Key<Int>("delta")

private val HODE = 26.dp
private val UKEDAG = 14.dp
private val DAGNR = 17.dp
private val FELT = 15.dp

private fun oppforinger(data: JSONObject): List<Oppf>? {
    val a = data.optJSONArray("oppforinger") ?: return null
    return (0 until a.length()).mapNotNull { i ->
        val o = a.optJSONObject(i) ?: return@mapNotNull null
        val fra = runCatching { LocalDate.parse(o.getString("fra")) }.getOrNull() ?: return@mapNotNull null
        val til = o.str("til")?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: fra
        Oppf(o.optString("id", "$i"), o.optString("tekst"), fra, if (til.isBefore(fra)) fra else til,
            o.optBoolean("heldag"), o.str("farge"))
    }
}

/** Svart eller hvit tekst, ut fra hvor lys fyllfargen er. */
private fun tekstPaa(c: Color): Color =
    if (0.299f * c.red + 0.587f * c.green + 0.114f * c.blue > 0.6f) Color(0xFF15181C) else Color.White

@Composable
private fun MaanedInnhold(c: Context, p: Preferences, appWidgetId: Int) {
    val tekstFarge = GlanceTheme.colors.onSurface
    val svak = GlanceTheme.colors.onSurfaceVariant
    val oppsett = Intent(c, KonfigActivity::class.java)
        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
        .setData(Uri.parse("widget://oppsett/$appWidgetId"))

    Column(
        modifier = GlanceModifier.fillMaxSize().cornerRadius(16.dp)
            .background(GlanceTheme.colors.widgetBackground).padding(8.dp)
    ) {
        if (p[N.modul] == null) {
            Text("Trykk for å sette opp",
                modifier = GlanceModifier.fillMaxSize().clickable(actionStartActivity(oppsett)),
                style = TextStyle(color = tekstFarge, fontSize = 14.sp))
            return@Column
        }
        val modul = Lager.modul(c, p[N.modul])
        val data = p[N.data]?.let { runCatching { JSONObject(it) }.getOrNull() }
        val feil = p[N.feil]
        val idag = LocalDate.now(ZoneId.systemDefault())
        val maaned = data?.str("maned")?.let { runCatching { YearMonth.parse(it) }.getOrNull() }
            ?: YearMonth.from(idag)
        val erDenne = maaned == YearMonth.from(idag)

        // Overskrift: ‹ måned › [I dag] … tittel ＋ tid ↻
        Row(modifier = GlanceModifier.fillMaxWidth().height(HODE), verticalAlignment = Alignment.CenterVertically) {
            Text("‹", modifier = GlanceModifier.padding(horizontal = 6.dp)
                .clickable(actionRunCallback<MaanedNav>(actionParametersOf(deltaKey to -1))),
                style = TextStyle(color = tekstFarge, fontSize = 20.sp, fontWeight = FontWeight.Bold))
            val url = data?.str("url")
            Text(
                maaned.format(maanedNavn).replaceFirstChar { it.uppercase() },
                modifier = if (url != null) GlanceModifier.clickable(visUrl(url)) else GlanceModifier,
                style = TextStyle(color = tekstFarge, fontWeight = FontWeight.Bold, fontSize = 15.sp),
                maxLines = 1,
            )
            Text("›", modifier = GlanceModifier.padding(horizontal = 6.dp)
                .clickable(actionRunCallback<MaanedNav>(actionParametersOf(deltaKey to 1))),
                style = TextStyle(color = tekstFarge, fontSize = 20.sp, fontWeight = FontWeight.Bold))
            if (!erDenne) {
                Text("I dag", modifier = GlanceModifier.padding(horizontal = 4.dp)
                    .clickable(actionRunCallback<MaanedNav>(actionParametersOf(deltaKey to 0))),
                    style = TextStyle(color = GlanceTheme.colors.primary, fontSize = 13.sp, fontWeight = FontWeight.Bold))
            }
            Spacer(GlanceModifier.defaultWeight())
            data?.str("tittel")?.let {
                Text(it, style = TextStyle(color = svak, fontSize = 11.sp), maxLines = 1)
            }
            val nyUrl = modul?.ny?.str("url")
            if (nyUrl != null) {
                val dato = if (erDenne) idag else maaned.atDay(1)
                Text("＋", modifier = GlanceModifier.padding(start = 8.dp)
                    .clickable(visUrl(nyUrl.replace("{dato}", dato.toString()))),
                    style = TextStyle(color = tekstFarge, fontSize = 18.sp))
            }
            OppfriskKnapp(p, svak)
        }

        if (data == null) {
            Text(feil ?: "Henter …", style = TextStyle(color = svak, fontSize = 13.sp),
                modifier = GlanceModifier.padding(top = 6.dp).clickable(
                    if (feil != null && feil.contains("på nytt")) actionStartActivity(oppsett)
                    else actionRunCallback<Oppfrisk>()))
            return@Column
        }

        // Ukedager
        Row(modifier = GlanceModifier.fillMaxWidth().height(UKEDAG)) {
            ukedager.forEach { d ->
                Text(d, modifier = GlanceModifier.defaultWeight(),
                    style = TextStyle(color = svak, fontSize = 11.sp, textAlign = TextAlign.Center))
            }
        }

        // Mål: rutebredde og hvor mange felt det er plass til per uke
        val str = LocalSize.current
        val forsteMandag = maaned.atDay(1).minusDays((maaned.atDay(1).dayOfWeek.value - 1).toLong())
        val uker = (ChronoUnit.DAYS.between(forsteMandag, maaned.atEndOfMonth()) / 7 + 1).toInt()
        val rute: Dp = (str.width - 16.dp - 1.dp) / 7
        val ukeHoyde: Dp = (str.height - 16.dp - HODE - UKEDAG - 1.dp) / uker
        val antallFelt = ((ukeHoyde - DAGNR) / FELT).toInt().coerceIn(1, 6)

        val alle = oppforinger(data)
        val dager = data.optJSONObject("dager") ?: JSONObject()
        val dagSti = data.str("dag")
        val modulId = p[N.modul]!!

        Column(modifier = GlanceModifier.fillMaxWidth().defaultWeight().cornerRadius(6.dp)
            .background(linjeFarge).padding(0.5.dp)) {
            for (u in 0 until uker) {
                val mandag = forsteMandag.plusWeeks(u.toLong())
                Box(modifier = GlanceModifier.fillMaxWidth().defaultWeight()) {
                    // Bakerst: ruter med linjer, og trykkflate per dag
                    Row(modifier = GlanceModifier.fillMaxSize()) {
                        for (k in 0..6) {
                            val dato = mandag.plusDays(k.toLong())
                            val trykk = dagSti?.let { sti ->
                                actionStartActivity(Intent(c, DagActivity::class.java)
                                    .putExtra(DagActivity.MODUL, modulId)
                                    .putExtra(DagActivity.STI, sti.replace("{dato}", dato.toString()))
                                    .putExtra(DagActivity.DATO, dato.toString())
                                    // unik data per rute, ellers gjenbrukes samme PendingIntent
                                    .setData(Uri.parse("widget://dag/$appWidgetId/$dato")))
                            }
                            Box(modifier = GlanceModifier.defaultWeight().fillMaxHeight().padding(0.5.dp)
                                .let { m -> if (trykk != null) m.clickable(trykk) else m }) {
                                Box(modifier = GlanceModifier.fillMaxSize().background(
                                    if (YearMonth.from(dato) == maaned) GlanceTheme.colors.surface
                                    else GlanceTheme.colors.surfaceVariant)) {}
                            }
                        }
                    }
                    // Foran: dagnummer og felt (ikke klikkbare, trykk går til ruta bak)
                    Column(modifier = GlanceModifier.fillMaxSize()) {
                        Row(modifier = GlanceModifier.fillMaxWidth().height(DAGNR)) {
                            for (k in 0..6) {
                                val dato = mandag.plusDays(k.toLong())
                                DagNummer(dato, dato == idag, YearMonth.from(dato) == maaned, rute, tekstFarge, svak)
                            }
                        }
                        if (alle != null) {
                            val uke = leggUtUke(mandag, alle, antallFelt)
                            uke.felt.forEachIndexed { l, rad ->
                                val pluss = if (l == uke.felt.size - 1) uke.pluss else null
                                Row(modifier = GlanceModifier.fillMaxWidth().height(FELT)) {
                                    for ((start, lengde, o) in biter(rad, pluss)) {
                                        when {
                                            pluss != null && pluss[start] > 0 ->
                                                Text("+${pluss[start]}", modifier = GlanceModifier.width(rute),
                                                    style = TextStyle(color = svak, fontSize = 10.sp,
                                                        fontWeight = FontWeight.Bold, textAlign = TextAlign.Center),
                                                    maxLines = 1)
                                            o == null -> Spacer(GlanceModifier.width(rute))
                                            else -> Stolpe(o, rute * lengde, tekstFarge)
                                        }
                                    }
                                }
                            }
                        } else {
                            // Eldre moduler: bare prikker
                            Row(modifier = GlanceModifier.fillMaxWidth()) {
                                for (k in 0..6) {
                                    Prikker(dager.optJSONArray(mandag.plusDays(k.toLong()).toString()), rute)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DagNummer(dato: LocalDate, idag: Boolean, iMaaned: Boolean, rute: Dp,
                      tekstFarge: ColorProvider, svak: ColorProvider) {
    Box(modifier = GlanceModifier.width(rute).height(DAGNR), contentAlignment = Alignment.TopCenter) {
        Text(
            dato.dayOfMonth.toString(),
            modifier = if (idag) GlanceModifier.width(20.dp).cornerRadius(10.dp)
                .background(GlanceTheme.colors.primary) else GlanceModifier.width(20.dp),
            style = TextStyle(
                color = when {
                    idag -> GlanceTheme.colors.onPrimary
                    iMaaned -> tekstFarge
                    else -> svak
                },
                fontSize = 11.sp, textAlign = TextAlign.Center,
                fontWeight = if (idag) FontWeight.Bold else FontWeight.Normal,
            ),
        )
    }
}

/** Heldag/flerdagers: fylt stolpe. Med klokkeslett: fargestrek til venstre og tekst. */
@Composable
private fun Stolpe(o: Oppf, bredde: Dp, tekstFarge: ColorProvider) {
    val f = farge(o.farge) ?: Color(0xFF9AA3AD)
    Box(modifier = GlanceModifier.width(bredde).height(FELT).padding(horizontal = 1.dp, vertical = 1.dp)) {
        if (o.heldag || o.flerdager) {
            Box(modifier = GlanceModifier.fillMaxSize().cornerRadius(3.dp).background(f),
                contentAlignment = Alignment.CenterStart) {
                Text(o.tekst, modifier = GlanceModifier.padding(horizontal = 3.dp),
                    style = TextStyle(color = ColorProvider(tekstPaa(f)), fontSize = 10.sp), maxLines = 1)
            }
        } else {
            Row(modifier = GlanceModifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Box(modifier = GlanceModifier.width(2.dp).fillMaxHeight().background(f)) {}
                Text(o.tekst, modifier = GlanceModifier.padding(start = 2.dp),
                    style = TextStyle(color = tekstFarge, fontSize = 10.sp), maxLines = 1)
            }
        }
    }
}

@Composable
private fun Prikker(prikker: org.json.JSONArray?, rute: Dp) {
    Row(modifier = GlanceModifier.width(rute).padding(top = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (prikker != null) for (i in 0 until minOf(4, prikker.length())) {
            val f = farge(prikker.optJSONObject(i)?.str("farge")) ?: Color.Gray
            if (i > 0) Spacer(GlanceModifier.width(2.dp))
            Box(modifier = GlanceModifier.size(7.dp).cornerRadius(4.dp).background(f)) {}
        }
    }
}

/** ‹ (-1), › (+1), «I dag» (0). Husker måneden i widgetens tilstand og henter med ?maned=. */
class MaanedNav : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val delta = parameters[deltaKey] ?: return
        val p = getAppWidgetState<Preferences>(context, PreferencesGlanceStateDefinition, glanceId)
        val denne = YearMonth.now(ZoneId.systemDefault())
        val vist = p[N.data]?.let { runCatching { YearMonth.parse(JSONObject(it).getString("maned")) }.getOrNull() }
            ?: p[N.maned]?.let { runCatching { YearMonth.parse(it) }.getOrNull() } ?: denne
        var ny = if (delta == 0) denne else vist.plusMonths(delta.toLong())
        // Modulen godtar 12 måneder bak og 24 frem
        if (ny.isBefore(denne.minusMonths(12))) ny = denne.minusMonths(12)
        if (ny.isAfter(denne.plusMonths(24))) ny = denne.plusMonths(24)
        updateAppWidgetState(context, glanceId) {
            if (ny == denne) it.remove(N.maned) else it[N.maned] = ny.toString()
            it[N.navTid] = System.currentTimeMillis()
            it[N.henter] = System.currentTimeMillis()
        }
        MaanedWidget().update(context, glanceId)
        Oppdatering.hentWidget(context, glanceId)
    }
}
