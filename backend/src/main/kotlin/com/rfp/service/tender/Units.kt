package com.rfp.service.tender

import com.rfp.service.catalog.ValueNormalizer
import kotlin.math.pow
import kotlin.math.round

/**
 * Units as tenders print them, and conversion between them.
 *
 * In code rather than in the `unit_conversion` table because a missing row there returns the value unconverted, and
 * a requirement of 4 inches then compares as 4 mm. Here an unknown pair is null, and the caller flags the line.
 */
object Units {
    private class Unit(val dimension: String, val factor: Double, val addend: Double = 0.0, vararg val names: String)

    private val measures = listOf(
        Unit("length", 0.001, 0.0, "mm", "millimeter", "millimetre", "مم", "ملم"), Unit("length", 0.01, 0.0, "cm", "سم"),
        Unit("length", 1.0, 0.0, "m", "metre", "meter", "متر", "م"), Unit("length", 1000.0, 0.0, "km"),
        Unit("length", 0.0254, 0.0, "in", "inch", "inches", "\"", "''", "”", "″", "بوصة", "انش", "إنش"),
        Unit("length", 0.3048, 0.0, "ft", "feet", "foot"),
        Unit("area", 1.0, 0.0, "mm2", "sqmm", "sq.mm", "sq mm", "مم2"), Unit("area", 100.0, 0.0, "cm2"), Unit("area", 1e6, 0.0, "m2", "sqm", "sq.m", "م2"),
        Unit("flow", 1.0, 0.0, "m3/h", "m3/hr", "cmh", "cbm/h", "م3/س", "م3/ساعة"), Unit("flow", 3.6, 0.0, "l/s", "lps", "ltr/s"),
        Unit("flow", 0.06, 0.0, "l/min", "lpm"), Unit("flow", 1.699011, 0.0, "cfm", "ft3/min"), Unit("flow", 0.2271247, 0.0, "gpm", "usgpm"),
        Unit("pressure", 1.0, 0.0, "pa"), Unit("pressure", 1e3, 0.0, "kpa"), Unit("pressure", 1e6, 0.0, "mpa"),
        Unit("pressure", 1e5, 0.0, "bar", "bars", "بار"), Unit("pressure", 100.0, 0.0, "mbar"), Unit("pressure", 6894.757, 0.0, "psi", "psig"),
        Unit("pressure", 249.0889, 0.0, "in w.g.", "in wg", "in.wg", "in w.g", "inwg", "in. w.g.", "in h2o"), Unit("pressure", 9.80665, 0.0, "mmh2o", "mm w.g."),
        Unit("current", 1.0, 0.0, "a", "amp", "amps", "ampere", "amperes", "أمبير", "امبير"), Unit("current", 0.001, 0.0, "ma"), Unit("current", 1000.0, 0.0, "ka"),
        Unit("voltage", 1.0, 0.0, "v", "volt", "volts", "vac", "vdc", "v ac", "v dc", "فولت"), Unit("voltage", 1000.0, 0.0, "kv"), Unit("voltage", 0.001, 0.0, "mv"),
        Unit("power", 1.0, 0.0, "w", "watt", "watts", "واط"), Unit("power", 1000.0, 0.0, "kw", "كيلوواط", "ك.و"), Unit("power", 1e6, 0.0, "mw"),
        Unit("power", 745.6999, 0.0, "hp", "bhp", "حصان"),
        Unit("apparent", 1.0, 0.0, "va"), Unit("apparent", 1000.0, 0.0, "kva"), Unit("apparent", 1e6, 0.0, "mva"),
        Unit("frequency", 1.0, 0.0, "hz", "هرتز", "هيرتز"), Unit("frequency", 1000.0, 0.0, "khz"), Unit("frequency", 1e6, 0.0, "mhz"),
        Unit("temperature", 1.0, 0.0, "°c", "c", "degc", "deg c", "ºc"), Unit("temperature", 5.0 / 9, -160.0 / 9, "°f", "f", "degf", "deg f", "ºf"),
        Unit("resistance", 1.0, 0.0, "ω", "ohm", "ohms"), Unit("resistance", 1000.0, 0.0, "kω", "kohm"), Unit("resistance", 1e6, 0.0, "mω", "mohm"),
        Unit("mass", 1.0, 0.0, "kg", "كغم", "كغ"), Unit("mass", 0.001, 0.0, "g"), Unit("mass", 1000.0, 0.0, "ton", "tonne", "tonnes"), Unit("mass", 0.45359237, 0.0, "lb", "lbs"),
        Unit("time", 1.0, 0.0, "s", "sec", "second", "seconds"), Unit("time", 60.0, 0.0, "min", "minute", "minutes"), Unit("time", 3600.0, 0.0, "h", "hr", "hour", "hours"),
        Unit("volume", 1.0, 0.0, "l", "ltr", "litre", "litres", "liter", "liters", "لتر"), Unit("volume", 1000.0, 0.0, "m3", "cum", "م3"), Unit("volume", 3.785412, 0.0, "gal", "gallon", "gallons"),
        Unit("sound", 1.0, 0.0, "db", "dba", "db(a)"), Unit("speed", 1.0, 0.0, "rpm", "r.p.m", "r/min", "rev/min", "دورة في الدقيقة", "دورة بالدقيقة", "دورة/دقيقة", "دورة / دقيقة", "لفة في الدقيقة", "لفة بالدقيقة", "لفة/دقيقة"), Unit("colour", 1.0, 0.0, "k", "kelvin"),
        Unit("flux", 1.0, 0.0, "lm", "lumen", "lumens"), Unit("percent", 1.0, 0.0, "%", "percent", "pct"),
    )
    private val byName = measures.flatMap { unit -> unit.names.map { it to unit } }.toMap()

    /** Units things are counted or billed in; a quantity in any other unit is flagged (§5.1 V3). */
    private val counting = setOf(
        "no", "nos", "no's", "nr", "ea", "each", "pc", "pcs", "piece", "pieces", "unit", "units", "u", "set", "sets", "pair", "pairs", "pr", "lot", "lots",
        "ls", "l.s", "lump sum", "lumpsum", "item", "items", "job", "roll", "rolls", "box", "boxes", "coil", "coils", "drum", "drums", "length", "lengths",
        "lm", "rm", "l.m", "m.l", "ml", "lin.m", "lin m", "m.run", "bag", "bags", "sheet", "sheets", "point", "points", "pt", "pts", "kit", "kits", "month", "months",
        "day", "days", "bottle", "bottles", "pack", "packs", "sum", "عدد", "قطعة", "قطع", "حبة", "مجموعة", "طقم", "م.ط", "مط", "متر طولي", "مقطوع", "مقطوعية", "بالمقطوع", "لفة", "كيس", "نقطة", "زوج", "وحدة", "شهر", "يوم",
    )

    fun normalize(unit: String): String = ValueNormalizer.latinDigits(unit).lowercase().trim()
        .replace('²', '2').replace('³', '3').replace("^", "").replace(Regex("""\s+"""), " ")
        .let { if (it in byName) it else it.trimEnd('.') }

    fun isKnown(unit: String): Boolean = normalize(unit).let { it in counting || it in byName || it == AWG }

    fun isMeasure(unit: String): Boolean = normalize(unit).let { it in byName || it == AWG }

    /** Every way of printing the unit [unit] means, itself included. */
    fun spellings(unit: String): Collection<String> = normalize(unit).let { byName[it]?.names?.toList() ?: listOf(it) }

    /** What kind of quantity [unit] measures, or null for a counting or unknown unit. */
    fun dimension(unit: String): String? = normalize(unit).let { if (it == AWG) "area" else byName[it]?.dimension }

    /**
     * The unit a property's name says it is measured in: `coil_voltage_v` in V, `width_in` in inches. Null when it names
     * none.
     */
    fun ofProperty(name: String): String? {
        val parts = name.lowercase().split('_')
        if (parts.size > 1) parts.last().takeIf { it in byName }?.let { return it }
        return if (parts.any { it.startsWith("volt") }) "v" else null
    }

    /** [value] in unit [to], or null when either unit is unknown or they measure different things. */
    fun convert(value: Double, from: String, to: String): Double? {
        val source = normalize(from)
        val target = normalize(to)
        if (source == target) return value
        if (source == AWG) return if (byName[target]?.dimension != "area") null else
            tidy(0.012668 * 92.0.pow((36 - value) / 19.5) / byName.getValue(target).factor, 1e4)
        val a = byName[source] ?: return null
        val b = byName[target] ?: return null
        if (a.dimension != b.dimension) return null
        // Printed temperatures are whole degrees; the decimals of 40 °F in °C are arithmetic, not precision.
        return tidy((value * a.factor + a.addend - b.addend) / b.factor, if (a.dimension == "temperature") 10.0 else 1e4)
    }

    private fun tidy(value: Double, scale: Double) = round(value * scale) / scale
    private const val AWG = "awg"
}
