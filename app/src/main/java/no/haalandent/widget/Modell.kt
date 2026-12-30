package no.haalandent.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.glance.GlanceId
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import org.json.JSONObject
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/** Én rad i form=liste (kjoreregler.md avsnitt 9). */
data class Rad(
    val start: OffsetDateTime?, val slutt: OffsetDateTime?, val heldag: Boolean,
    val ikon: String?, val tekst: String, val undertekst: String?, val farge: Color?,
    val ferdig: Boolean?, val url: String?, val handling: String?,
    val steg: Steg? = null, val forfalt: Boolean = false,
    val bilde: String? = null,   // sti til profilbilde (hentes med token, se Bilder)
)

/** Gjeldende steg på et gjøremål; `ferdig`/`handling` på raden gjelder da dette steget. */
data class Steg(val tekst: String, val nr: Int, val antall: Int, val gjort: Boolean)

val varselFarge = Color(0xFFE5534B)
val datoKort: DateTimeFormatter = DateTimeFormatter.ofPattern("d.M")

/** Optimistisk avkrysning: marker raden med denne handlingen som ferdig i lagret JSON. */
fun markerFerdig(data: String, handling: String): String = runCatching {
    val o = JSONObject(data)
    val a = o.optJSONArray("rader") ?: return data
    for (i in 0 until a.length()) {
        val r = a.getJSONObject(i)
        if (r.optJSONObject("handling")?.optString("id") == handling) {
            r.put("ferdig", true)
            r.optJSONObject("steg")?.put("gjort", true)
        }
    }
    o.toString()
}.getOrDefault(data)

fun JSONObject.str(n: String): String? = if (isNull(n)) null else optString(n).takeIf { it.isNotEmpty() }

fun tid(s: String?) = s?.let { runCatching { OffsetDateTime.parse(it) }.getOrNull() }

fun farge(s: String?): Color? = s?.let {
    runCatching { Color(android.graphics.Color.parseColor(it)) }.getOrNull()
}

val klokke: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

fun rader(data: JSONObject): List<Rad> {
    val a = data.optJSONArray("rader") ?: return emptyList()
    return (0 until a.length()).map { i ->
        val o = a.getJSONObject(i)
        Rad(
            start = tid(o.str("start")), slutt = tid(o.str("slutt")),
            heldag = o.optBoolean("heldag"), ikon = o.str("ikon"),
            tekst = o.optString("tekst"), undertekst = o.str("undertekst"),
            farge = farge(o.str("farge")),
            ferdig = if (!o.has("ferdig") || o.isNull("ferdig")) null else o.getBoolean("ferdig"),
            url = o.str("url"),
            handling = o.optJSONObject("handling")?.str("id"),
            steg = o.optJSONObject("steg")?.let { st ->
                Steg(st.optString("tekst"), st.optInt("nr"), st.optInt("antall"), st.optBoolean("gjort"))
            },
            forfalt = o.optBoolean("forfalt"),
            bilde = o.str("bilde"),
        )
    }
}

/** Kontrakten: skjul når slutt (ellers start) er passert og raden ikke venter på avkrysning. */
fun synlig(r: Rad, naa: OffsetDateTime): Boolean {
    val grense = r.slutt ?: r.start ?: return true
    return !(grense.isBefore(naa) && r.ferdig != false)
}

/** Hvilken form en widget har, ut fra mottakerklassen. */
fun formFor(c: Context, appWidgetId: Int): String =
    when (AppWidgetManager.getInstance(c).getAppWidgetInfo(appWidgetId)?.provider?.className) {
        MaanedWidgetMottaker::class.java.name -> "maned"
        KnappWidgetMottaker::class.java.name -> "knapper"
        StreakWidgetMottaker::class.java.name -> "streak"
        else -> "liste"
    }

fun widgetFor(c: Context, id: GlanceId): GlanceAppWidget =
    when (formFor(c, GlanceAppWidgetManager(c).getAppWidgetId(id))) {
        "maned" -> MaanedWidget()
        "knapper" -> KnappWidget()
        "streak" -> StreakWidget()
        else -> ListeWidget()
    }

/** En linje i liste-widgeten: datooverskrift eller rad. */
sealed class Linje {
    data class Dato(val tekst: String, val forste: Boolean) : Linje()
    data class R(val rad: Rad) : Linje()
}

private val datoOverskrift = java.time.format.DateTimeFormatter.ofPattern("EEE d. MMM", java.util.Locale.forLanguageTag("nb"))

/**
 * Grupperer rader per dato (lokal dato for `start`), sortert på dato, så heldag, så klokkeslett.
 * Forfalte rader samles øverst under «Forfalt». Er alt på samme dag (i dag), vises ingen overskrift.
 */
fun grupper(rader: List<Rad>, idag: java.time.LocalDate, sone: java.time.ZoneId): List<Linje> {
    // Pågående flerdagers som startet før i dag hører til i dag
    fun dato(r: Rad) = maxOf(r.start?.atZoneSameInstant(sone)?.toLocalDate() ?: idag, idag)
    val forfalt = rader.filter { it.forfalt }
    val grupper = rader.filterNot { it.forfalt }.groupBy { dato(it) }.toSortedMap()
    val sortert = grupper.mapValues { (_, l) ->
        l.sortedWith(compareBy<Rad>({ !it.heldag }, { it.start }))
    }
    if (forfalt.isEmpty() && (sortert.isEmpty() || (sortert.size == 1 && sortert.keys.first() == idag))) {
        return sortert.values.flatten().map { Linje.R(it) }
    }
    val ut = mutableListOf<Linje>()
    if (forfalt.isNotEmpty()) {
        ut += Linje.Dato("Forfalt", true)
        forfalt.forEach { ut += Linje.R(it) }
    }
    for ((d, l) in sortert) {
        val navn = d.format(datoOverskrift)
        val tekst = when (d) {
            idag -> "I dag, $navn"
            idag.plusDays(1) -> "I morgen, $navn"
            else -> navn.replaceFirstChar { it.uppercase() }
        }
        ut += Linje.Dato(tekst, ut.isEmpty())
        l.forEach { ut += Linje.R(it) }
    }
    return ut
}

/**
 * Når Glance feiler under tegning: vis feilen (klasse, melding, øverste linjer i vår kode) i stedet
 * for «Kan ikke vise innhold», og lagre den så den også vises i appen. Trykk åpner appen.
 */
fun visWidgetFeil(c: Context, appWidgetId: Int, widget: String, t: Throwable) {
    val linjer = t.stackTrace.filter { it.className.startsWith("no.haalandent") }.take(4)
        .joinToString("\n") { "${it.fileName}:${it.lineNumber} ${it.methodName}" }
    val tekst = "${t.javaClass.simpleName}: ${t.message ?: ""}".take(400) +
        (t.cause?.let { "\nÅrsak: ${it.javaClass.simpleName}: ${it.message ?: ""}".take(300) } ?: "") +
        (if (linjer.isNotEmpty()) "\n$linjer" else "")
    c.getSharedPreferences("lager", Context.MODE_PRIVATE).edit()
        .putString("siste_widgetfeil", "$widget (${java.time.LocalDateTime.now().withNano(0)}):\n$tekst").apply()
    val rv = android.widget.RemoteViews(c.packageName, R.layout.widget_feil)
    rv.setTextViewText(R.id.feil_tittel, "Widgetfeil ($widget, app ${versjon(c)})")
    rv.setTextViewText(R.id.feil_tekst, tekst)
    rv.setOnClickPendingIntent(R.id.feil_rot, android.app.PendingIntent.getActivity(c, 0,
        android.content.Intent(c, MainActivity::class.java), android.app.PendingIntent.FLAG_IMMUTABLE))
    AppWidgetManager.getInstance(c).updateAppWidget(appWidgetId, rv)
}

fun versjon(c: Context): String =
    runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull() ?: "?"
