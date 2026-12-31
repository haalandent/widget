package no.haalandent.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.Preferences
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.currentState
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ColumnScope
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextAlign
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import org.json.JSONObject
import kotlin.random.Random

class StreakWidgetMottaker : GlanceAppWidgetReceiver() {
    override val glanceAppWidget = StreakWidget()

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        Oppdatering.startPeriodisk(context)
    }
}

/**
 * Form=streak (kjoreregler 9): fargeovergang + motiv, stort streak-tall, siste sju dager, varsel,
 * gjøremål som store flater under hverandre, duell og feirende tilstand. Handlinger som form knapper.
 */
class StreakWidget : GlanceAppWidget() {
    override val stateDefinition = TrygtLager
    override val sizeMode = SizeMode.Exact

    override fun onCompositionError(context: Context, glanceId: GlanceId, appWidgetId: Int, throwable: Throwable) {
        visWidgetFeil(context, appWidgetId, "Streak", throwable)
    }

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val appWidgetId = GlanceAppWidgetManager(context).getAppWidgetId(id)
        val oppsett = Intent(context, KonfigActivity::class.java)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            .setData(Uri.parse("widget://oppsett/$appWidgetId"))
        provideContent { StreakInnhold(context, currentState(), oppsett) }
    }
}

private val hvit = ColorProvider(Color.White)
private val hvitSvak = ColorProvider(Color(0xD9FFFFFF))
private val hvitDempet = ColorProvider(Color(0xA6FFFFFF))
private val flate = ColorProvider(Color(0x38FFFFFF))
private val flateFerdig = ColorProvider(Color(0x1FFFFFFF))
private const val GAP = 5f

/** Farger fra `tema`; standard når feltet mangler. */
class Tema(val fra: Int, val til: Int, val aksent: Int, val aksentTekst: Int, val motiv: String?) {
    val aksentP get() = ColorProvider(Color(aksent))
    val aksentTekstP get() = ColorProvider(Color(aksentTekst))
    fun aksent(alfa: Float) = ColorProvider(Color(aksent).copy(alpha = alfa))

    companion object {
        fun fra(o: JSONObject?): Tema {
            fun f(n: String, std: Long): Int = o?.str(n)
                ?.let { runCatching { android.graphics.Color.parseColor(it) }.getOrNull() } ?: std.toInt()
            return Tema(f("fra", 0xFF3B3F9A), f("til", 0xFF7A3FA8), f("aksent", 0xFFFFD45C),
                f("aksent_tekst", 0xFF3A2A00), o?.str("motiv"))
        }
    }
}

/** Bakgrunn som bilde (Glance har ikke fargeovergang): overgang, motiv (eller `ikon` dempet), konfetti når ferdig. */
object StreakBakgrunn {
    private val cache = LruCache<String, Bitmap>(4)
    private val konfettiFarger = intArrayOf(0xFFFFFFFF.toInt(), 0xFFFF6B9A.toInt(), 0xFF6BE3FF.toInt(), 0xFFA7FF6B.toInt())

    fun lag(c: Context, m: Modul?, tema: Tema, ikon: String?, w: Dp, h: Dp, fest: Boolean): Bitmap {
        val tetthet = minOf(c.resources.displayMetrics.density, 2f)
        val bw = (w.value * tetthet).toInt().coerceIn(40, 900)
        val bh = (h.value * tetthet).toInt().coerceIn(40, 900)
        val motiv = Bilder.lokalRaa(c, m, tema.motiv)
        val nokkel = "${m?.id}|${tema.fra}|${tema.til}|${tema.aksent}|${tema.motiv}|${motiv != null}|$ikon|$bw|$bh|$fest"
        cache.get(nokkel)?.let { return it }

        val b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val cv = Canvas(b)
        val r = 16f * tetthet
        cv.clipPath(Path().apply {
            addRoundRect(RectF(0f, 0f, bw.toFloat(), bh.toFloat()), r, r, Path.Direction.CW)
        })
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        p.shader = LinearGradient(0f, 0f, bw * 0.6f, bh.toFloat(), tema.fra, tema.til, Shader.TileMode.CLAMP)
        cv.drawRect(0f, 0f, bw.toFloat(), bh.toFloat(), p)
        p.shader = null

        // Motiv nede til høyre, delvis utenfor kanten, dempet så hvit tekst kan leses
        val side = minOf(bw, bh) * 0.95f
        val venstre = bw - side * 0.78f
        val topp = bh - side * 0.82f
        if (motiv != null) {
            p.alpha = 140
            cv.drawBitmap(motiv, null, RectF(venstre, topp, venstre + side, topp + side), p)
        } else if (ikon != null) {
            p.alpha = 70
            p.textSize = side * 0.7f
            p.textAlign = Paint.Align.CENTER
            cv.drawText(ikon, venstre + side / 2f, topp + side * 0.75f, p)
        }
        p.alpha = 255

        if (fest) {
            val rnd = Random(7)
            repeat(46) {
                p.color = if (it % 3 == 0) tema.aksent else konfettiFarger[it % konfettiFarger.size]
                val x = rnd.nextFloat() * bw
                val y = rnd.nextFloat() * bh * 0.7f
                val s = (3f + rnd.nextFloat() * 4f) * tetthet
                cv.save()
                cv.rotate(rnd.nextFloat() * 180f, x, y)
                if (it % 2 == 0) cv.drawRect(x, y, x + s, y + s * 0.45f, p) else cv.drawCircle(x, y, s * 0.4f, p)
                cv.restore()
            }
        }
        cache.put(nokkel, b)
        return b
    }
}

/** Hva som får plass, i prioritert rekkefølge (kjoreregler 9). */
private data class Plan(
    val nGjoremal: Int, val nKnapper: Int, val hoyde: Float,
    val varsel: Boolean, val uke: Boolean, val melding: Boolean, val nDuell: Int, val neste: Boolean,
) {
    val poeng get() = (nGjoremal + nKnapper) * 1000 + (if (varsel) 100 else 0) + (if (uke) 30 else 0) +
        (if (melding) 50 else 0) + nDuell * 5 + (if (neste) 1 else 0) + hoyde.toInt() / 4
}

private fun planlegg(tilgjengelig: Float, hode: Float, nGj: Int, nKn: Int, ferdig: Boolean, harVarsel: Boolean,
                     harUke: Boolean, harMelding: Boolean, nDuell: Int, harNeste: Boolean, hoyde: Float,
                     ukeHoyde: Float): Plan {
    var rest = tilgjengelig - hode
    var g = 0
    var k = 0
    if (ferdig) rest -= 50f + GAP
    else for (i in 0 until nGj) {
        if (rest >= hoyde + GAP || i == 0) { rest -= hoyde + GAP; g++ } else break
    }
    for (i in 0 until nKn) {
        val kh = hoyde - 4f
        if (rest >= kh + GAP || (g == 0 && i == 0 && !ferdig)) { rest -= kh + GAP; k++ } else break
    }
    val melding = harMelding && rest >= 15f
    if (melding) rest -= 15f
    val varsel = harVarsel && rest >= 30f + GAP
    if (varsel) rest -= 30f + GAP
    val uke = harUke && rest >= ukeHoyde + GAP
    if (uke) rest -= ukeHoyde + GAP
    var d = 0
    if (nDuell > 0 && rest >= 16f * 2 + GAP) {
        rest -= GAP
        while (d < nDuell && rest >= 16f) { rest -= 16f; d++ }
    }
    val neste = harNeste && rest >= 14f
    return Plan(g, k, hoyde, varsel, uke, melding, d, neste)
}

private fun beste(vararg planer: Plan) = planer.maxBy { it.poeng }

@Composable
private fun StreakInnhold(c: Context, p: Preferences, oppsett: Intent) {
    val str = LocalSize.current
    if (p[N.modul] == null) {
        Box(GlanceModifier.fillMaxSize().cornerRadius(16.dp).background(Color(0xFF3B3F9A))
            .clickable(actionStartActivity(oppsett)), contentAlignment = Alignment.Center) {
            Text("Trykk for å sette opp", style = TextStyle(color = hvit, fontSize = 14.sp))
        }
        return
    }
    val data = p[N.data]?.let { runCatching { JSONObject(it) }.getOrNull() }
    val modul = Lager.modul(c, p[N.modul])
    val tema = Tema.fra(data?.optJSONObject("tema"))
    val ferdig = data?.optJSONObject("ferdig")
    val bg = StreakBakgrunn.lag(c, modul, tema, data?.str("ikon"), str.width, str.height, ferdig != null)
    val feil = p[N.feil]

    Box(GlanceModifier.fillMaxSize().cornerRadius(16.dp)) {
        Image(ImageProvider(bg), contentDescription = null, modifier = GlanceModifier.fillMaxSize(),
            contentScale = ContentScale.FillBounds)
        Column(GlanceModifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 10.dp)) {
            if (data == null) {
                Text(feil ?: "Henter …", style = TextStyle(color = hvit, fontSize = 13.sp),
                    modifier = GlanceModifier.fillMaxSize().clickable(
                        if (feil != null && feil.contains("på nytt")) actionStartActivity(oppsett)
                        else actionRunCallback<Oppfrisk>()))
                return@Column
            }
            if (str.width >= 250.dp) Bred(p, data, tema, feil) else Smal(p, data, tema, feil)
        }
    }
}

private fun liste(data: JSONObject, navn: String, maks: Int): List<JSONObject> {
    val a = data.optJSONArray(navn) ?: return emptyList()
    return (0 until minOf(maks, a.length())).mapNotNull { a.optJSONObject(it) }
}

/** Én kolonne (2×2, 2×3 …): streak i toppen, så varsel, uke, handlinger, duell. */
@Composable
private fun ColumnScope.Smal(p: Preferences, data: JSONObject, tema: Tema, feil: String?) {
    val str = LocalSize.current
    val gj = liste(data, "gjoremal", 4)
    val kn = liste(data, "knapper", 3)
    val duell = liste(data, "duell", 3)
    val uke = liste(data, "uke", 7)
    val varsel = data.optJSONObject("varsel")
    val ferdig = data.optJSONObject("ferdig")
    val streak = data.optJSONObject("streak")
    val melding = feil ?: p[N.melding]
    val bredde = str.width.value - 24f
    val celle = minOf(24f, (bredde - 6 * 3f) / 7f)
    val args = { h: Float ->
        planlegg(str.height.value - 20f, 42f, gj.size, kn.size, ferdig != null, varsel != null,
            uke.isNotEmpty(), melding != null, duell.size, streak?.str("neste") != null, h, celle)
    }
    val plan = beste(args(48f), args(44f))
    val opptatt = venter(p)
    val url = data.str("url")

    Hode(p, data, tema, url, stort = 34)
    if (plan.varsel && varsel != null) { Mellom(); Varsel(varsel, tema, opptatt) }
    if (plan.uke) { Mellom(); Uke(uke, tema, celle) }
    Spacer(GlanceModifier.defaultWeight())
    if (plan.melding && melding != null) Liten(melding, hvit)
    Handlinger(gj.take(plan.nGjoremal), kn.take(plan.nKnapper), ferdig, data, tema, opptatt, plan.hoyde)
    if (plan.nDuell > 0) { Mellom(); Duell(duell.take(plan.nDuell), tema) }
    if (plan.neste) streak?.str("neste")?.let { Liten(it, hvitDempet) }
}

/** 4×2 og bredere: streak og uke til venstre, varsel og handlinger til høyre, duell nederst når høyden tillater. */
@Composable
private fun ColumnScope.Bred(p: Preferences, data: JSONObject, tema: Tema, feil: String?) {
    val str = LocalSize.current
    val gj = liste(data, "gjoremal", 4)
    val kn = liste(data, "knapper", 3)
    val duell = liste(data, "duell", 3)
    val uke = liste(data, "uke", 7)
    val varsel = data.optJSONObject("varsel")
    val ferdig = data.optJSONObject("ferdig")
    val streak = data.optJSONObject("streak")
    val melding = feil ?: p[N.melding]
    val venstreBredde = (str.width.value - 24f - 10f) * 0.44f
    val celle = minOf(24f, (venstreBredde - 6 * 3f) / 7f)
    val hoyEnok = str.height.value >= 230f
    val duellHoyde = if (hoyEnok && duell.isNotEmpty()) GAP + 16f * duell.size else 0f
    val tilgjengelig = str.height.value - 20f - duellHoyde
    val args = { h: Float ->
        planlegg(tilgjengelig, 18f, gj.size, kn.size, ferdig != null, varsel != null,
            false, melding != null, 0, false, h, celle)
    }
    val plan = beste(args(48f), args(44f))
    val opptatt = venter(p)
    val url = data.str("url")
    val aapne = if (url != null) GlanceModifier.clickable(visUrl(url)) else GlanceModifier

    Row(GlanceModifier.fillMaxWidth().defaultWeight()) {
        Column(aapne.width(venstreBredde.dp).fillMaxHeight()) {
            Tittel(data, hvitSvak)
            StreakTall(streak, tema, stort = 44)
            Spacer(GlanceModifier.defaultWeight())
            if (uke.isNotEmpty()) Uke(uke, tema, celle)
            streak?.str("neste")?.let { Spacer(GlanceModifier.height(3.dp)); Liten(it, hvitDempet) }
        }
        Spacer(GlanceModifier.width(10.dp))
        Column(GlanceModifier.defaultWeight().fillMaxHeight()) {
            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (plan.melding && melding != null) melding else "", modifier = GlanceModifier.defaultWeight(),
                    style = TextStyle(color = hvit, fontSize = 11.sp), maxLines = 1)
                OppfriskKnapp(p, hvitDempet)
            }
            if (plan.varsel && varsel != null) { Mellom(); Varsel(varsel, tema, opptatt) }
            Spacer(GlanceModifier.defaultWeight())
            Handlinger(gj.take(plan.nGjoremal), kn.take(plan.nKnapper), ferdig, data, tema, opptatt, plan.hoyde)
        }
    }
    if (duellHoyde > 0f) { Mellom(); Duell(duell, tema) }
}

@Composable
private fun Mellom() = Spacer(GlanceModifier.height(GAP.dp))

@Composable
private fun Liten(tekst: String, farge: ColorProvider) =
    Text(tekst, style = TextStyle(color = farge, fontSize = 11.sp), maxLines = 1)

@Composable
private fun Tittel(data: JSONObject, farge: ColorProvider) {
    val t = listOfNotNull(data.str("ikon"), data.str("tittel")).joinToString(" ")
    Text(t, style = TextStyle(color = farge, fontSize = 12.sp, fontWeight = FontWeight.Medium), maxLines = 1)
}

/** Smal topp: stort tall | merke + tekst over tittel | ↻ */
@Composable
private fun Hode(p: Preferences, data: JSONObject, tema: Tema, url: String?, stort: Int) {
    val streak = data.optJSONObject("streak")
    val aapne = if (url != null) GlanceModifier.clickable(visUrl(url)) else GlanceModifier
    Row(GlanceModifier.fillMaxWidth().height(42.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(aapne.defaultWeight(), verticalAlignment = Alignment.CenterVertically) {
            val antall = streak?.optInt("antall", 0) ?: 0
            if (antall > 0) {
                Text("$antall", style = TextStyle(color = hvit, fontSize = stort.sp, fontWeight = FontWeight.Bold),
                    maxLines = 1)
                Spacer(GlanceModifier.width(6.dp))
                Column(GlanceModifier.defaultWeight()) {
                    Text(listOfNotNull(streak?.str("merke"), streak?.str("tekst")).joinToString(" "),
                        style = TextStyle(color = hvit, fontSize = 13.sp, fontWeight = FontWeight.Bold), maxLines = 1)
                    Tittel(data, hvitSvak)
                }
            } else {
                Column(GlanceModifier.defaultWeight()) {
                    Text(streak?.str("tekst") ?: "Start streaken",
                        style = TextStyle(color = hvit, fontSize = 18.sp, fontWeight = FontWeight.Bold), maxLines = 1)
                    Tittel(data, hvitSvak)
                }
            }
        }
        OppfriskKnapp(p, hvitDempet)
    }
}

/** Bred venstre side: tall og merke på én linje, tekst under. */
@Composable
private fun StreakTall(streak: JSONObject?, tema: Tema, stort: Int) {
    val antall = streak?.optInt("antall", 0) ?: 0
    if (antall > 0) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$antall", style = TextStyle(color = hvit, fontSize = stort.sp, fontWeight = FontWeight.Bold), maxLines = 1)
            streak?.str("merke")?.let {
                Spacer(GlanceModifier.width(4.dp))
                Text(it, style = TextStyle(fontSize = (stort * 0.6f).sp))
            }
        }
        streak?.str("tekst")?.let {
            Text(it, style = TextStyle(color = hvit, fontSize = 13.sp, fontWeight = FontWeight.Bold), maxLines = 1)
        }
    } else {
        Text(streak?.str("tekst") ?: "Start streaken",
            style = TextStyle(color = hvit, fontSize = 20.sp, fontWeight = FontWeight.Bold), maxLines = 2)
    }
}

/** Sju ruter, eldst først; siste = i dag med hvit ring. */
@Composable
private fun Uke(uke: List<JSONObject>, tema: Tema, celle: Float) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        uke.forEachIndexed { i, d ->
            if (i > 0) Spacer(GlanceModifier.width(3.dp))
            val status = d.str("status")
            val (farge, tekstFarge) = when (status) {
                "holdt" -> tema.aksentP to tema.aksentTekstP
                "delvis" -> tema.aksent(0.5f) to hvit
                "unntak" -> ColorProvider(Color(0x66FFFFFF)) to hvit
                "fri" -> ColorProvider(Color(0x26FFFFFF)) to hvitDempet
                "sprakk" -> ColorProvider(Color(0xFFFF5A5F)) to hvit
                "mangler" -> ColorProvider(Color(0xFFFF9F43)) to hvit
                "venter" -> ColorProvider(Color(0x40FFFFFF)) to hvit
                else -> ColorProvider(Color(0x14FFFFFF)) to hvitDempet
            }
            val etikett = if (status == "unntak") "🃏" else d.optString("dag")
            val stil = TextStyle(color = tekstFarge, fontSize = (celle * 0.45f).sp, fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center)
            if (i == uke.lastIndex) {
                Box(GlanceModifier.size(celle.dp).cornerRadius(7.dp).background(hvit), contentAlignment = Alignment.Center) {
                    Box(GlanceModifier.size((celle - 4f).dp).cornerRadius(5.dp).background(farge),
                        contentAlignment = Alignment.Center) { Text(etikett, style = stil, maxLines = 1) }
                }
            } else {
                Box(GlanceModifier.size(celle.dp).cornerRadius(6.dp).background(farge),
                    contentAlignment = Alignment.Center) { Text(etikett, style = stil, maxLines = 1) }
            }
        }
    }
}

/** Stripe i aksentfarge; trykkbar når den har `handling`. */
@Composable
private fun Varsel(v: JSONObject, tema: Tema, opptatt: String?) {
    val h = v.optJSONObject("handling")
    val hid = h?.str("id")
    var m = GlanceModifier.fillMaxWidth().height(30.dp).cornerRadius(10.dp).background(tema.aksentP)
    if (hid != null && opptatt == null) m = m.clickable(actionRunCallback<TrykkKnapp>(actionParametersOf(knappKey to hid)))
    Row(m.padding(horizontal = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (hid != null && opptatt == hid) "Registrerer …" else "⚠️ " + v.optString("tekst"),
            modifier = GlanceModifier.defaultWeight(),
            style = TextStyle(color = tema.aksentTekstP, fontSize = 13.sp, fontWeight = FontWeight.Bold), maxLines = 1)
        if (hid != null) Text("›", style = TextStyle(color = tema.aksentTekstP, fontSize = 18.sp, fontWeight = FontWeight.Bold))
    }
}

@Composable
private fun Handlinger(gj: List<JSONObject>, kn: List<JSONObject>, ferdig: JSONObject?, data: JSONObject,
                       tema: Tema, opptatt: String?, hoyde: Float) {
    var forste = true
    fun mellom() = if (forste) { forste = false; false } else true
    if (ferdig != null) {
        Ferdig(ferdig, data.optJSONObject("streak"), tema)
        forste = false
    } else for (g in gj) {
        if (mellom()) Spacer(GlanceModifier.height(GAP.dp))
        Gjoremal(g, tema, opptatt, hoyde)
    }
    for (k in kn) {
        if (mellom()) Spacer(GlanceModifier.height(GAP.dp))
        StreakKnapp(k, tema, opptatt, hoyde - 4f)
    }
}

/** Full bredde, ring til venstre (tom -> ✓ i aksentfarge). Optimistisk: avkrysset straks ved trykk. */
@Composable
private fun Gjoremal(g: JSONObject, tema: Tema, opptatt: String?, hoyde: Float) {
    val id = g.optString("id")
    val denne = opptatt == id
    val gjort = g.optBoolean("ferdig") || denne
    var m = GlanceModifier.fillMaxWidth().height(hoyde.dp).cornerRadius(14.dp).background(if (gjort) flateFerdig else flate)
    if (!gjort && opptatt == null) m = m.clickable(actionRunCallback<TrykkKnapp>(actionParametersOf(knappKey to id)))
    Row(m.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        val ring = 26.dp
        if (gjort) {
            Box(GlanceModifier.size(ring).cornerRadius(13.dp).background(tema.aksentP), contentAlignment = Alignment.Center) {
                Text("✓", style = TextStyle(color = tema.aksentTekstP, fontSize = 15.sp, fontWeight = FontWeight.Bold))
            }
        } else {
            Box(GlanceModifier.size(ring).cornerRadius(13.dp).background(hvit), contentAlignment = Alignment.Center) {
                Box(GlanceModifier.size(20.dp).cornerRadius(10.dp).background(Color(tema.fra))) {}
            }
        }
        Spacer(GlanceModifier.width(10.dp))
        val tittel = listOfNotNull(g.str("ikon"), g.optString("tittel")).joinToString(" ")
        Text(tittel, modifier = GlanceModifier.defaultWeight(), maxLines = 1, style = TextStyle(
            color = if (gjort) hvitDempet else hvit, fontSize = 16.sp, fontWeight = FontWeight.Bold))
    }
}

@Composable
private fun StreakKnapp(k: JSONObject, tema: Tema, opptatt: String?, hoyde: Float) {
    val id = k.optString("id")
    val hoved = k.optBoolean("hoved")
    val etikett = if (opptatt == id) "Registrerer …" else listOfNotNull(k.str("ikon"), k.optString("tittel")).joinToString(" ")
    var m = GlanceModifier.fillMaxWidth().height(hoyde.dp).cornerRadius(12.dp)
        .background(if (hoved) tema.aksentP else flate)
    if (opptatt == null) m = m.clickable(actionRunCallback<TrykkKnapp>(actionParametersOf(knappKey to id)))
    Box(m, contentAlignment = Alignment.Center) {
        Text(etikett, maxLines = 1, style = TextStyle(
            color = if (hoved) tema.aksentTekstP else if (opptatt != null && opptatt != id) hvitDempet else hvit,
            fontSize = 15.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center))
    }
}

/** Feirende tilstand i stedet for gjøremål. */
@Composable
private fun Ferdig(f: JSONObject, streak: JSONObject?, tema: Tema) {
    Row(GlanceModifier.fillMaxWidth().height(50.dp).cornerRadius(14.dp).background(tema.aksentP).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("🎉", style = TextStyle(fontSize = 26.sp))
        Spacer(GlanceModifier.width(8.dp))
        Column(GlanceModifier.defaultWeight()) {
            Text(f.optString("tekst", "Alt gjort i dag!"), maxLines = 1,
                style = TextStyle(color = tema.aksentTekstP, fontSize = 15.sp, fontWeight = FontWeight.Bold))
            val antall = streak?.optInt("antall", 0) ?: 0
            if (antall > 0) Text(listOfNotNull("$antall", streak?.str("merke"), streak?.str("tekst")).joinToString(" "),
                maxLines = 1, style = TextStyle(color = tema.aksentTekstP, fontSize = 12.sp))
        }
    }
}

/** Inntil tre rader, egen rad uthevet i aksentfarge. `plass` valgfri (standard rekkefølgen). */
@Composable
private fun Duell(duell: List<JSONObject>, tema: Tema) {
    Column(GlanceModifier.fillMaxWidth()) {
        duell.forEachIndexed { i, d ->
            val meg = d.optBoolean("meg")
            val farge = if (meg) tema.aksentP else hvitSvak
            val vekt = if (meg) FontWeight.Bold else FontWeight.Normal
            Row(GlanceModifier.fillMaxWidth().height(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${d.optInt("plass", i + 1)}. ${d.optString("navn")}", modifier = GlanceModifier.defaultWeight(), maxLines = 1,
                    style = TextStyle(color = farge, fontSize = 12.sp, fontWeight = vekt))
                d.str("i_dag")?.let {
                    Text(it, style = TextStyle(color = farge, fontSize = 11.sp, fontWeight = vekt))
                    Spacer(GlanceModifier.width(8.dp))
                }
                Text("${d.optInt("poeng")} p", style = TextStyle(color = farge, fontSize = 12.sp, fontWeight = FontWeight.Bold))
            }
        }
    }
}
