package no.haalandent.widget

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Én oppføring i månedsvisningen (`oppforinger[]` i form=maned). */
data class Oppf(
    val id: String, val tekst: String, val fra: LocalDate, val til: LocalDate,
    val heldag: Boolean, val farge: String?,
) {
    val flerdager get() = til.isAfter(fra)
}

/**
 * Plassering av én uke: `felt[l][k]` = oppføringen i felt (rad) l, ukedag k (0 = mandag), eller null.
 * `pluss[k]` > 0 betyr at siste felt den dagen viser «+N» i stedet.
 */
class UkeOppsett(val felt: List<List<Oppf?>>, val pluss: IntArray)

/**
 * Legger oppføringene ut i `antallFelt` felt, som Samsung Kalender:
 * flerdagers først (som sammenhengende stolper, samme felt alle dager), så enkeltoppføringer
 * i rekkefølgen modulen sendte dem. Får ikke alt plass, viser siste felt «+N» den dagen.
 */
fun leggUtUke(mandag: LocalDate, alle: List<Oppf>, antallFelt: Int): UkeOppsett {
    val sondag = mandag.plusDays(6)
    val n = antallFelt.coerceAtLeast(1)
    val iUka = alle.filter { !it.til.isBefore(mandag) && !it.fra.isAfter(sondag) }
    // Stabil sortering: flerdagers først, tidligst start, lengst først; ellers modulens rekkefølge
    val sortert = iUka.sortedWith(
        compareBy<Oppf>({ if (it.flerdager) 0 else 1 }, { if (it.flerdager) maxOf(it.fra, mandag) else LocalDate.MIN })
            .thenByDescending { if (it.flerdager) ChronoUnit.DAYS.between(it.fra, it.til) else 0L }
    )
    val felt = Array(n) { arrayOfNulls<Oppf>(7) }
    val skjult = IntArray(7)
    for (o in sortert) {
        val s = ChronoUnit.DAYS.between(mandag, maxOf(o.fra, mandag)).toInt()
        val e = ChronoUnit.DAYS.between(mandag, minOf(o.til, sondag)).toInt()
        val l = (0 until n).firstOrNull { l -> (s..e).all { felt[l][it] == null } }
        if (l == null) for (k in s..e) skjult[k]++ else for (k in s..e) felt[l][k] = o
    }
    val pluss = IntArray(7)
    for (k in 0..6) if (skjult[k] > 0) {
        pluss[k] = skjult[k] + if (felt[n - 1][k] != null) 1 else 0
        felt[n - 1][k] = null
    }
    return UkeOppsett(felt.map { it.toList() }, pluss)
}

/** Sammenhengende biter av ett felt: (startdag, antall dager, oppføring eller null) – maks 7. */
fun biter(rad: List<Oppf?>, pluss: IntArray?): List<Triple<Int, Int, Oppf?>> {
    val ut = mutableListOf<Triple<Int, Int, Oppf?>>()
    var k = 0
    while (k < 7) {
        val o = rad[k]
        if (o == null || (pluss != null && pluss[k] > 0)) {
            ut += Triple(k, 1, null); k++; continue
        }
        var lengde = 1
        while (k + lengde < 7 && rad[k + lengde] === o && !(pluss != null && pluss[k + lengde] > 0)) lengde++
        ut += Triple(k, lengde, o)
        k += lengde
    }
    return ut
}
