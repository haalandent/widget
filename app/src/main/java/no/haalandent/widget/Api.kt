package no.haalandent.widget

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

class ApiFeil(val status: Int, melding: String) : Exception(melding)

/** Klient for widget-kontrakt v1 (kjoreregler.md avsnitt 9). */
object Api {
    private const val STI = "/api/widget/v1"

    /** Paring: engangskode -> token. Returnerer modulens id i lageret. */
    suspend fun par(c: Context, url: String, kode: String): String {
        if (url == DEMO_URL) {
            return Lager.leggTil(c, DEMO_URL, "Demo", null, Demo.typer(), null, DemoAlarm.spek())
        }
        val base = url.trimEnd('/')
        require(base.startsWith("https://")) { "Bare https-adresser støttes" }
        val svar = kall("POST", "$base$STI/par", null,
            JSONObject().put("kode", kode).put("enhet", "${Build.MANUFACTURER} ${Build.MODEL}"))
        val token = svar.getString("token")
        val rot = kall("GET", "$base$STI", token, null)
        return Lager.leggTil(c, base, rot.optString("tittel", svar.optString("tittel", base)),
            token, rot.optJSONArray("typer") ?: JSONArray(), rot.optJSONObject("ny"), rot.optJSONObject("alarmer"))
    }

    /** Henter typer på nytt (f.eks. etter at modulen har fått nye). */
    suspend fun oppdaterTyper(c: Context, m: Modul) {
        if (m.erDemo) {
            Lager.leggTil(c, DEMO_URL, "Demo", null, Demo.typer(), null, DemoAlarm.spek())
            return
        }
        val rot = kall("GET", "${m.url}$STI", tokenFor(c, m), null)
        Lager.leggTil(c, m.url, rot.optString("tittel", m.tittel), Lager.token(m),
            rot.optJSONArray("typer") ?: JSONArray(), rot.optJSONObject("ny"), rot.optJSONObject("alarmer"))
    }

    suspend fun hent(c: Context, m: Modul, type: String, param: String): JSONObject {
        if (m.erDemo) return Demo.hent(c, type)
        val q = if (param.isBlank()) "" else "?$param"
        return kall("GET", "${m.url}$STI/$type$q", tokenFor(c, m), null, c, m)
    }

    /** `sti` fra form=maned sitt `dag`-felt, med {dato} byttet ut. */
    suspend fun hentSti(c: Context, m: Modul, sti: String): JSONObject {
        if (m.erDemo) return Demo.hent(c, "min-dag")
        return kall("GET", m.url + sti, tokenFor(c, m), null, c, m)
    }

    suspend fun handling(c: Context, m: Modul, id: String): JSONObject {
        if (m.erDemo) return Demo.handling(c, id)
        return kall("POST", "${m.url}$STI/handling", tokenFor(c, m), JSONObject().put("id", id), c, m)
    }

    /** GET /alarmer (kjoreregler 9). `tidsfrist` i ms (kort når alarmen er i ferd med å ringe). */
    suspend fun alarmer(c: Context, m: Modul, param: String, tidsfrist: Int = 15_000): JSONObject {
        if (m.erDemo) return DemoAlarm.hent(c)
        val q = if (param.isBlank()) "" else "?$param"
        return kall("GET", "${m.url}$STI/alarmer$q", tokenFor(c, m), null, c, m, tidsfrist)
    }

    /**
     * /alarmer for alle valgte personer, slått sammen til ett svar (laveste gyldig_til).
     * Feiler ett kall, feiler hele (planleggeren beholder da forrige liste; tjenesten ringer likevel).
     */
    suspend fun alarmerAlle(c: Context, m: Modul, tidsfrist: Int = 15_000): JSONObject {
        val alle = JSONArray()
        var gyldig: String? = null
        var tittel: String? = null
        for (q in m.alarmSporringer) {
            val svar = alarmer(c, m, q, tidsfrist)
            val a = svar.optJSONArray("alarmer") ?: JSONArray()
            for (i in 0 until a.length()) alle.put(a.get(i))
            val g = svar.str("gyldig_til")
            val forrige = tid(gyldig)
            if (g != null && (forrige == null || tid(g)?.isBefore(forrige) == true)) gyldig = g
            if (tittel == null) tittel = svar.str("tittel")
        }
        return JSONObject().put("tittel", tittel ?: JSONObject.NULL).put("gyldig_til", gyldig ?: JSONObject.NULL)
            .put("alarmer", alle)
    }

    /** PUT /vekk {endpoint}: modulen lagrer UnifiedPush-endepunktet for dette tokenet. */
    suspend fun vekkSett(c: Context, m: Modul, endpoint: String) {
        kall("PUT", "${m.url}$STI/vekk", tokenFor(c, m), JSONObject().put("endpoint", endpoint), c, m)
    }

    /** DELETE /vekk: modulen glemmer endepunktet. */
    suspend fun vekkFjern(c: Context, m: Modul) {
        kall("DELETE", "${m.url}$STI/vekk", tokenFor(c, m), null, c, m)
    }

    private fun tokenFor(c: Context, m: Modul): String =
        Lager.token(m) ?: throw ApiFeil(401, "Tilgangen er trukket. Legg til modulen på nytt.")

    private suspend fun kall(
        metode: String, adresse: String, token: String?, body: JSONObject?,
        c: Context? = null, m: Modul? = null, tidsfrist: Int = 15_000,
    ): JSONObject = withContext(Dispatchers.IO) {
        val con = URL(adresse).openConnection() as HttpURLConnection
        try {
            con.requestMethod = metode
            con.connectTimeout = minOf(10_000, tidsfrist)
            con.readTimeout = tidsfrist
            con.setRequestProperty("Accept", "application/json")
            if (token != null) con.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                con.doOutput = true
                con.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                con.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val status = con.responseCode
            val tekst = (if (status in 200..299) con.inputStream else con.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (status !in 200..299) {
                val melding = runCatching { JSONObject(tekst).optString("melding") }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: "Feil $status"
                if (status == 401 && c != null && m != null) Lager.slettToken(c, m.id)
                throw ApiFeil(status, melding)
            }
            if (tekst.isBlank()) JSONObject() else JSONObject(tekst)
        } finally {
            con.disconnect()
        }
    }
}

/** Innebygd demo-modul med oppdiktede data, for test uten server. */
object Demo {
    fun typer(): JSONArray = JSONArray()
        .put(JSONObject().put("id", "min-dag").put("tittel", "Min dag").put("form", "liste").put("param", JSONArray()))
        .put(JSONObject().put("id", "familie").put("tittel", "Familiens dag").put("form", "liste").put("param", JSONArray()))
        .put(JSONObject().put("id", "maned").put("tittel", "Månedskalender").put("form", "maned").put("param", JSONArray()))
        .put(JSONObject().put("id", "sovn").put("tittel", "Søvn").put("form", "knapper").put("param", JSONArray()))
        .put(JSONObject().put("id", "streak").put("tittel", "Tannpuss-streak").put("form", "streak").put("param", JSONArray()))

    fun hent(c: Context, type: String): JSONObject {
        if (type == "maned") return maned()
        if (type == "sovn") return DemoSovn.hent(c)
        if (type == "streak") return DemoStreak.hent(c)
        val sone = ZoneId.systemDefault()
        val i_dag = LocalDate.now(sone)
        val fmt = DateTimeFormatter.ISO_OFFSET_DATE_TIME
        fun t(h: Int, m: Int) = ZonedDateTime.of(i_dag, LocalTime.of(h, m), sone).format(fmt)
        val naa = ZonedDateTime.now(sone)
        val snart = naa.plusMinutes(30).withSecond(0).withNano(0)
        val ferdig = Lager.demoFerdig(c)

        fun rad(id: String, start: String, slutt: String?, tekst: String, ikon: String?,
                farge: String, under: String? = null, kryss: Boolean = false, heldag: Boolean = false) =
            JSONObject().put("id", id).put("start", start).put("slutt", slutt ?: JSONObject.NULL)
                .put("heldag", heldag).put("ikon", ikon ?: JSONObject.NULL).put("tekst", tekst)
                .put("undertekst", under ?: JSONObject.NULL).put("farge", farge)
                .put("ferdig", if (kryss) id in ferdig else JSONObject.NULL)
                .put("url", JSONObject.NULL)
                .put("handling", if (kryss) JSONObject().put("id", id)
                    .put("tittel", if (id in ferdig) "Angre" else "Ferdig") else JSONObject.NULL)

        val rader = JSONArray()
        rader.put(rad("d1", t(0, 0), t(23, 59), "Planleggingsdag", "🏫", "#8E7CC3", heldag = true))
        rader.put(rad("d2", t(7, 0), t(7, 30), "Frokost", "🥣", "#4A90D9", kryss = true))
        rader.put(rad("d3", snart.format(fmt), snart.plusMinutes(15).format(fmt), "Hente i barnehagen", "🚗", "#E67E22", "Ola", kryss = true))
        rader.put(rad("d4", t(17, 0), t(17, 45), "Middag: taco", "🌮", "#27AE60"))
        rader.put(rad("d5", t(19, 0), t(20, 0), "Fotball", "⚽", "#C0392B", "Bane 2"))
        if (type == "familie") {
            rader.put(rad("d6", t(8, 0), t(15, 0), "Skole", "🎒", "#16A085", "Kari"))
        }
        val sortert = (0 until rader.length()).map { rader.getJSONObject(it) }
            .sortedWith(compareBy({ !it.optBoolean("heldag") }, { it.getString("start") }))
        return JSONObject()
            .put("tittel", if (type == "familie") "Familiens dag (demo)" else "Min dag (demo)")
            .put("url", JSONObject.NULL)
            .put("oppdatert", naa.format(fmt))
            .put("gyldig_til", naa.plusHours(1).format(fmt))
            .put("rader", JSONArray(sortert))
    }

    private fun maned(): JSONObject {
        val idag = LocalDate.now()
        val farger = listOf("#4A90D9", "#E67E22", "#27AE60", "#C0392B")
        val dager = JSONObject()
        for (d in 1..idag.lengthOfMonth()) {
            val n = (d * 7) % 5 // 0–4 prikker, fast mønster
            if (n == 0) continue
            val a = JSONArray()
            for (i in 0 until n.coerceAtMost(4)) a.put(JSONObject().put("farge", farger[i]))
            dager.put(idag.withDayOfMonth(d).toString(), a)
        }
        return JSONObject()
            .put("tittel", "Kalender (demo)").put("url", JSONObject.NULL)
            .put("maned", idag.toString().substring(0, 7))
            .put("oppdatert", ZonedDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            .put("gyldig_til", ZonedDateTime.now().plusHours(1).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            .put("dager", dager)
            .put("dag", "/api/widget/v1/dag?dato={dato}")
            .put("oppforinger", demoOppforinger(idag))
    }

    /** Oppdiktede oppføringer: flerdagers over ukeskifte, heldag, klokkeslett og en full dag (+N). */
    private fun demoOppforinger(idag: LocalDate): JSONArray {
        val m = idag.withDayOfMonth(1)
        fun o(id: String, tekst: String, fra: Int, til: Int, heldag: Boolean, kl: String?, farge: String) =
            JSONObject().put("id", id).put("tekst", tekst)
                .put("fra", m.plusDays(fra - 1L).toString()).put("til", m.plusDays(til - 1L).toString())
                .put("heldag", heldag).put("kl", kl ?: JSONObject.NULL).put("farge", farge)
        val siste = idag.lengthOfMonth()
        return JSONArray()
            .put(o("f1", "🏖 Ferie", 5, 9, true, null, "#E67E22"))
            .put(o("f2", "🎂 Bursdag Kari", 3, 3, true, null, "#8E7CC3"))
            .put(o("f3", "Tannlege", 3, 3, false, "09:00", "#4A90D9"))
            .put(o("f4", "Fotball", 12, 12, false, "17:30", "#C0392B"))
            .put(o("f5", "Foreldremøte", 12, 12, false, "19:00", "#9AA3AD"))
            .put(o("f6", "Middag hos besteforeldre", 12, 12, false, "16:00", "#27AE60"))
            .put(o("f7", "Svømming", 12, 12, false, "18:00", "#4A90D9"))
            .put(o("f8", "Bibliotek", 12, 12, false, "15:00", "#16A085"))
            .put(o("f9", "Hytta", minOf(20, siste), minOf(23, siste), true, null, "#27AE60"))
            .put(o("f10", "Frisør", minOf(21, siste), minOf(21, siste), false, "10:00", "#C0392B"))
    }

    fun handling(c: Context, id: String): JSONObject {
        if (id.startsWith("sovn|")) return DemoSovn.handling(c, id)
        if (id.startsWith("streak|")) return DemoStreak.handling(c, id)
        if (id.startsWith("demoalarm|")) return DemoAlarm.handling(c, id)
        val s = Lager.demoFerdig(c).toMutableSet()
        val ny = s.add(id)
        if (!ny) s.remove(id)
        Lager.settDemoFerdig(c, s)
        return JSONObject().put("melding", if (ny) "Krysset av" else "Angret").put("oppdater", true)
    }
}

/** Demo-søvn: Ingen natt -> Lagt -> Sover <-> Våken -> Stått opp, med «Angre» i 2 min. */
object DemoSovn {
    private const val FIL = "demo_sovn"
    private val fmt = DateTimeFormatter.ofPattern("HH:mm")

    private fun p(c: Context) = c.getSharedPreferences(FIL, Context.MODE_PRIVATE)

    private val knappTekst = mapOf(
        "lagt" to ("Lagt" to "🛏"), "sovnet" to ("Sovnet" to "😴"), "vaknet" to ("Våknet" to "👀"),
        "sovnet_igjen" to ("Sovnet igjen" to "😴"), "opp" to ("Stått opp" to "☀"), "angre" to ("Angre" to "↩"),
    )

    fun hent(c: Context): JSONObject {
        val pr = p(c)
        val tilstand = pr.getString("tilstand", "ingen")!!
        val siden = pr.getString("siden", null)
        val angreTil = pr.getLong("angre_til", 0L)
        val naa = System.currentTimeMillis()
        val (ikon, tekst) = when (tilstand) {
            "lagt" -> "🛏" to "Lagt"
            "sover" -> "🌙" to "Sover"
            "vaaken" -> "👀" to "Våken"
            else -> "☀" to "Ingen natt"
        }
        val valg = when (tilstand) {
            "lagt" -> listOf("sovnet", "opp")
            "sover" -> listOf("vaknet", "opp")
            "vaaken" -> listOf("sovnet_igjen", "opp")
            else -> listOf("lagt")
        } + (if (naa < angreTil) listOf("angre") else emptyList())
        val knapper = JSONArray()
        valg.forEachIndexed { i, v ->
            val (t, ik) = knappTekst.getValue(v)
            knapper.put(JSONObject().put("id", "sovn|$tilstand|$v").put("tittel", t).put("ikon", ik)
                .put("hoved", i == 0))
        }
        val linjer = JSONArray()
        JSONArray(pr.getString("linjer", "[]")).let { a ->
            for (i in maxOf(0, a.length() - 4) until a.length()) linjer.put(JSONObject().put("tekst", a.getString(i)))
        }
        val gyldig = if (naa < angreTil) ZonedDateTime.now().plusSeconds((angreTil - naa) / 1000 + 1)
            else ZonedDateTime.now().plusHours(1)
        return JSONObject()
            .put("tittel", "Søvn (demo)").put("url", JSONObject.NULL)
            .put("oppdatert", ZonedDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            .put("gyldig_til", gyldig.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            .put("status", JSONObject().put("ikon", ikon).put("tekst", tekst)
                .put("undertekst", if (siden != null && tilstand != "ingen") "siden $siden" else JSONObject.NULL)
                .put("farge", JSONObject.NULL))
            .put("linjer", linjer)
            .put("knapper", knapper)
    }

    fun handling(c: Context, id: String): JSONObject {
        val (_, fra, valg) = id.split("|").let { Triple(it[0], it[1], it[2]) }
        val pr = p(c)
        val tilstand = pr.getString("tilstand", "ingen")!!
        if (fra != tilstand) return JSONObject().put("melding", "Allerede registrert").put("oppdater", true)
        val kl = LocalTime.now().format(fmt)
        val linjer = JSONArray(pr.getString("linjer", "[]"))
        val e = pr.edit()
        if (valg == "angre") {
            e.putString("tilstand", pr.getString("forrige", "ingen"))
                .putString("siden", pr.getString("forrige_siden", null))
                .putLong("angre_til", 0L)
            if (linjer.length() > 0) linjer.remove(linjer.length() - 1)
        } else {
            val ny = when (valg) { "lagt" -> "lagt"; "sovnet", "sovnet_igjen" -> "sover"; "vaknet" -> "vaaken"; else -> "ingen" }
            e.putString("forrige", tilstand).putString("forrige_siden", pr.getString("siden", null))
                .putString("tilstand", ny).putString("siden", kl)
                .putLong("angre_til", System.currentTimeMillis() + 120_000L)
            linjer.put("${knappTekst.getValue(valg).first} $kl")
        }
        e.putString("linjer", linjer.toString()).apply()
        return JSONObject().put("melding", if (valg == "angre") "Angret" else "Registrert $kl").put("oppdater", true)
    }
}

/** Demo-alarmer: to oppdiktede medisintidspunkter, om 2 og 32 min fra første henting. */
object DemoAlarm {
    private fun p(c: Context) = c.getSharedPreferences("demo_alarm", Context.MODE_PRIVATE)
    private val fmt = DateTimeFormatter.ofPattern("HH:mm")

    fun spek(): JSONObject = JSONObject().put("tittel", "Medisinalarm (demo)").put("param", JSONArray())

    fun hent(c: Context): JSONObject {
        val pr = p(c)
        val naa = System.currentTimeMillis()
        var base = pr.getLong("base", 0L)
        // Ny runde når forrige er over (siste stopp passert)
        if (base == 0L || naa > base + 30 * 60_000L + 60 * 60_000L) {
            base = (naa / 60_000L + 2) * 60_000L
            pr.edit().putLong("base", base).putStringSet("gitt", emptySet()).apply()
        }
        val gitt = pr.getStringSet("gitt", emptySet())!!
        val sone = ZoneId.systemDefault()
        fun iso(ms: Long) = java.time.Instant.ofEpochMilli(ms).atZone(sone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val alarmer = JSONArray()
        for ((n, kl) in listOf(base, base + 30 * 60_000L).withIndex()) {
            val id = "demoalarm|$n|$kl"
            val klTekst = java.time.Instant.ofEpochMilli(kl).atZone(sone).format(fmt)
            alarmer.put(JSONObject().put("id", id).put("kl", iso(kl)).put("ring_kl", iso(kl))
                .put("stopp_kl", iso(kl + 60 * 60_000L))
                .put("status", if (id in gitt) "gitt" else "venter").put("ring", true).put("grunn", JSONObject.NULL)
                .put("tittel", "Medisin kl. $klTekst – Demo").put("tekst", "Ikke registrert som gitt. (oppdiktet)")
                .put("handling", id))
        }
        return JSONObject().put("tittel", "Medisin – Demo").put("oppdatert", iso(naa))
            .put("gyldig_til", iso(naa + 30 * 60_000L)).put("alarmer", alarmer)
    }

    fun handling(c: Context, id: String): JSONObject {
        val pr = p(c)
        val s = pr.getStringSet("gitt", emptySet())!!.toMutableSet()
        val ny = s.add(id)
        pr.edit().putStringSet("gitt", s).apply()
        return JSONObject().put("melding", if (ny) "Registrert som gitt" else "Allerede registrert").put("oppdater", true)
    }
}

/** Demo for form streak: tre gjøremål i dag (ett glemt fra morgenen), «Angre» i 2 min, feiring når alt er gjort. */
object DemoStreak {
    private fun p(c: Context) = c.getSharedPreferences("demo_streak", Context.MODE_PRIVATE)
    private val iso = DateTimeFormatter.ISO_OFFSET_DATE_TIME
    private val gjoremal = listOf(
        Triple("morgen_trad", "Tanntråd morgen", "🧵"),
        Triple("kveld_puss", "Tannpuss", "🪥"),
        Triple("kveld_trad", "Tanntråd", "🧵"),
    )
    private val dagBokstav = listOf("M", "T", "O", "T", "F", "L", "S")

    private fun gjort(c: Context): MutableList<String> {
        val pr = p(c)
        val i_dag = LocalDate.now().toString()
        if (pr.getString("dato", null) != i_dag) pr.edit().putString("dato", i_dag).putString("gjort", "").apply()
        return pr.getString("gjort", "")!!.split(",").filter { it.isNotBlank() }.toMutableList()
    }

    fun hent(c: Context): JSONObject {
        val g = gjort(c)
        val naa = System.currentTimeMillis()
        val angreTil = p(c).getLong("angre_til", 0L)
        val alt = gjoremal.all { it.first in g }
        val antall = if (alt) 8 else 7
        val merke = "⚡"
        val i_dag = LocalDate.now()
        val historikk = listOf("holdt", "holdt", "unntak", "holdt", "holdt", "holdt")
        val uke = JSONArray()
        for (i in 6 downTo 0) {
            val d = i_dag.minusDays(i.toLong())
            val status = if (i == 0) (if (alt) "holdt" else if (g.isNotEmpty()) "delvis" else "venter") else historikk[6 - i]
            uke.put(JSONObject().put("dag", dagBokstav[d.dayOfWeek.value - 1]).put("status", status))
        }
        val morgenMangler = "morgen_trad" !in g
        val varsel = if (morgenMangler) JSONObject().put("tekst", "Morgen mangler: Tanntråd")
            .put("handling", JSONObject().put("id", "streak|morgen_trad").put("tittel", "Tanntråd morgen"))
            else JSONObject.NULL
        val gj = JSONArray()
        for ((id, tittel, ikon) in gjoremal.drop(1)) {
            gj.put(JSONObject().put("id", "streak|$id").put("tittel", tittel).put("ikon", ikon).put("ferdig", id in g))
        }
        val knapper = JSONArray()
        if (naa < angreTil) knapper.put(JSONObject().put("id", "streak|angre").put("tittel", "Angre").put("ikon", "↩️").put("hoved", false))
        val megPoeng = 26 + g.size
        val duell = listOf(
            JSONObject().put("navn", "Demo-Kari").put("poeng", 28).put("meg", false).put("i_dag", "4/4"),
            JSONObject().put("navn", "Deg").put("poeng", megPoeng).put("meg", true).put("i_dag", "${g.size + 1}/4"),
        ).sortedByDescending { it.getInt("poeng") }
        val gyldig = if (naa < angreTil) ZonedDateTime.now().plusSeconds((angreTil - naa) / 1000 + 1) else ZonedDateTime.now().plusHours(1)
        return JSONObject()
            .put("tittel", "Tannpuss (demo)").put("url", JSONObject.NULL)
            .put("oppdatert", ZonedDateTime.now().format(iso)).put("gyldig_til", gyldig.format(iso))
            .put("tema", JSONObject().put("fra", "#0A6F7C").put("til", "#2350C4").put("aksent", "#FFD45C")
                .put("aksent_tekst", "#3A2A00").put("motiv", JSONObject.NULL))
            .put("ikon", "🪥")
            .put("streak", JSONObject().put("antall", antall).put("tekst", "dager på rad").put("merke", merke)
                .put("neste", "${14 - antall} dager til 🚀"))
            .put("uke", uke)
            .put("varsel", varsel)
            .put("gjoremal", if (alt) JSONArray() else gj)
            .put("knapper", knapper)
            .put("duell", JSONArray(duell))
            .put("ferdig", if (alt) JSONObject().put("tekst", "Alt gjort i dag!") else JSONObject.NULL)
    }

    fun handling(c: Context, id: String): JSONObject {
        val g = gjort(c)
        val pr = p(c)
        val valg = id.removePrefix("streak|")
        if (valg == "angre") {
            val sist = pr.getString("sist", null)
            if (sist != null) g.remove(sist)
            pr.edit().putString("gjort", g.joinToString(",")).putLong("angre_til", 0L).remove("sist").apply()
            return JSONObject().put("melding", "Angret").put("oppdater", true)
        }
        if (valg in g) return JSONObject().put("melding", "Allerede registrert").put("oppdater", true)
        g.add(valg)
        pr.edit().putString("gjort", g.joinToString(",")).putString("sist", valg)
            .putLong("angre_til", System.currentTimeMillis() + 120_000L).apply()
        val alt = gjoremal.all { it.first in g }
        return JSONObject().put("melding", if (alt) "🎉 8 dager på rad!" else "Registrert").put("oppdater", true)
    }
}
