package com.rfp.service.tender

import com.rfp.service.PropertyNames
import com.rfp.service.SpecNumbers
import com.rfp.service.catalog.ValueNormalizer
import com.rfp.service.tender.ReviewReason.*
import java.math.BigDecimal

/**
 * The per-line half of §5.1 E4: what the model said, checked against the rows it cited. Values that cannot be
 * verified are removed and the line is flagged; nothing here asks a model anything.
 */
class LineValidator(classes: List<KnownClass>, private val confidenceFloor: Double = DEFAULT_CONFIDENCE_FLOOR) {

    private val classesByName = classes.associateBy { it.name.lowercase() }
    private val allNames = classes.flatMap { c -> c.attributes.map { it.name } }.toSet()

    fun validate(answer: AnswerLine, rows: List<SourceRow>): TenderLineDraft {
        val evidence = rows.joinToString(" | ") { it.evidence }
        val reasons = mutableSetOf<ReviewReason>()

        if (rows.any { it.hidden }) reasons += HIDDEN_ROW
        if (rows.any { it.doubtful }) reasons += READ_FROM_IMAGE
        if (rows.any { it.unresolvedDitto }) reasons += INHERIT_UNRESOLVED
        if (Garble.score(evidence) > Garble.LINE_LIMIT || PageTranscriber.ILLEGIBLE in evidence) reasons += GARBLED_TEXT
        if (Injection.isAttempt(evidence)) reasons += INJECTION_ATTEMPT_DETECTED

        val known = answer.className?.let { classesByName[it.trim().lowercase()] }
        val attributes = named(answer.attributes.map { mapped(it, known) }, known, reasons)
            .mapNotNull { checkAttribute(it, evidence, rows, known, reasons) }.distinctBy { it.name }
            .let { it + standardAttribute(it, answer, known, evidence) }
        if (known != null && attributes.any { unmapped(it, attributes, known) }) reasons += ATTRIBUTE_UNMAPPED
        val brands = brands(answer, evidence, reasons)
        if (known != null && hasUnreadFigure(answer, attributes, brands, rows)) reasons += FIGURE_UNREAD
        val qty = quantity(answer, rows, evidence, reasons)
        if (qty != null && qty.confidence < confidenceFloor) reasons += LOW_CONFIDENCE
        // "Complete with" may introduce ordinary fittings or a second product, and the price of guessing is an item
        // missing from the proposal.
        if (answer.composite || COMPLETE_WITH.containsMatchIn(evidence)) reasons += COMPOSITE_UNSPLIT

        // The number comes from its own column when there is one. The model's is used only if it is printed there.
        val lineNo = rows.firstNotNullOfOrNull { it.itemNo }
            ?: answer.lineNo?.takeIf { Grounding.isQuoted(it, evidence) }
            ?: ""

        return TenderLineDraft(
            lineNo = lineNo,
            rows = rows,
            // A description is prose and cannot be quoted, but a figure in it that the row does not state was invented.
            description = answer.description?.takeIf { Grounding.addsNoNumber(it, evidence) } ?: evidence,
            qty = qty,
            brands = brands,
            standards = answer.standards.filter { Grounding.isQuoted(it, evidence) }.distinct(),
            attributes = attributes,
            className = known?.name,
            classConfidence = answer.classConfidence.takeIf { known != null },
            inheritFrom = answer.inheritFrom,
            composite = answer.composite,
            parts = answer.parts.filter { Grounding.isQuoted(it.span, evidence) }.map { part ->
                part.copy(qty = part.qty?.takeIf { Grounding.statesNumber(it.toDouble(), part.span) })
            },
            reasons = reasons,
            canonical = canonical(attributes, known, reasons),
        )
    }

    /** Attribute values in the units and names of [className], for the matcher. Flags what does not convert. */
    fun canonical(attributes: List<LineAttribute>, className: String?): Pair<Map<String, Any>, Set<ReviewReason>> {
        val reasons = mutableSetOf<ReviewReason>()
        return canonical(attributes, className?.let { classesByName[it.lowercase()] }, reasons) to reasons
    }

    /** [attributes] under the names of [className], for what a line takes over from a line of another class. */
    fun named(attributes: List<LineAttribute>, className: String?): Pair<List<LineAttribute>, Set<ReviewReason>> {
        val reasons = mutableSetOf<ReviewReason>()
        return named(attributes, className?.let { classesByName[it.lowercase()] }, reasons).distinctBy { it.name } to reasons
    }

    // ---------------------------------------------------------------- quantity

    /**
     * The quantity column decides, not the model: a quantity is what gets ordered, and code can read a number from a
     * cell. Only a row with no such column falls back to what the model quoted.
     */
    private fun quantity(answer: AnswerLine, rows: List<SourceRow>, evidence: String, reasons: MutableSet<ReviewReason>): LineQty? {
        val shared = rows.any { it.sharedQty }
        if (shared) reasons += QTY_SHARED
        val printed = rows.mapNotNull { row -> row.value(ColumnRole.QTY)?.let { cell -> Quantities.parse(cell)?.let { Triple(row, cell, it) } } }
        val said = answer.qty

        if (printed.size == 1) {
            val (row, cell, qty) = printed.single()
            if (qty.value.signum() <= 0) { reasons += QTY_MISSING; return null }
            if (said != null && said.value.compareTo(qty.value) != 0) reasons += QTY_MISMATCH_COLUMN
            val unit = row.value(ColumnRole.UNIT) ?: qty.unit ?: said?.unit?.takeIf { Grounding.isQuoted(it, evidence) }
            return LineQty(qty.value, checkedUnit(unit, reasons), 1.0, cell)
        }
        // Two quantities in one line means two lines were joined, or a revision; a person has to say which.
        if (printed.size > 1) { reasons += QTY_MISMATCH_COLUMN; return null }
        if (said == null) { if (!shared) reasons += QTY_MISSING; return null }
        if (said.span == null || !Grounding.isQuoted(said.span, evidence) || !Grounding.statesNumber(said.value.toDouble(), said.span) || said.value.signum() <= 0) {
            reasons += NO_SOURCE_SPAN
            return null
        }
        return said.copy(unit = checkedUnit(said.unit?.takeIf { Grounding.isQuoted(it, evidence) }, reasons))
    }

    private fun checkedUnit(unit: String?, reasons: MutableSet<ReviewReason>): String? {
        if (unit != null && !Units.isKnown(unit)) reasons += UNIT_UNPARSEABLE
        return unit
    }

    // -------------------------------------------------------------- attributes

    private fun checkAttribute(
        said: LineAttribute, evidence: String, rows: List<SourceRow>, known: KnownClass?, reasons: MutableSet<ReviewReason>,
    ): LineAttribute? {
        val span = said.span ?: return null
        if (!Grounding.isQuoted(span, evidence)) { reasons += NO_SOURCE_SPAN; return null }
        val def = known?.attributes?.firstOrNull { it.name == said.name }
        // "24" answered as text is still the number 24, and "twin" is 2 where the class wants a number.
        val value = if (said.value !is String) said.value
            else numberOf(said.value) ?: Grounding.numberWord(said.value)?.takeIf { def?.datatype == "numeric" }?.let(BigDecimal::valueOf) ?: said.value

        when (value) {
            is BigDecimal -> {
                val stated = Grounding.statesNumber(value.toDouble(), span) &&
                    (said.valueHi == null || Grounding.statesNumber(said.valueHi.toDouble(), span))
                if (!stated) { reasons += VALUE_NOT_IN_SPAN; return null }
            }
            is String -> {
                if (def?.datatype == "numeric") reasons += VALUE_AMBIGUOUS
                // An Arabic span with an English value is a translation, which letters cannot check.
                val translated = span.any { it in '\u0600'..'\u06FF' } && value.none { it in '\u0600'..'\u06FF' }
                if (!translated && !Grounding.statesText(value, span)) reasons += VALUE_NOT_IN_SPAN
            }
        }
        // Reading kA as A is a factor of a thousand, so the unit has to be printed too, if only in the heading.
        val printedUnits = (listOf(span, evidence) + rows.flatMap { it.headers }).joinToString(" ")
        if (said.unit != null && Units.isMeasure(said.unit) && Units.spellings(said.unit).none { unitPrinted(it, printedUnits) }) {
            reasons += UNIT_MISMATCH
            return null
        }
        if (said.confidence < confidenceFloor) reasons += LOW_CONFIDENCE
        return said.copy(value = value)
    }

    /**
     * `airflow_cfm` for a class that lists `airflow_m3h` is the same attribute in another unit. Left under its own
     * name it would be compared with nothing, and no one would know.
     */
    private fun mapped(said: LineAttribute, known: KnownClass?): LineAttribute {
        if (known == null || known.attributes.any { it.name == said.name }) return said
        known.attributes.filter { words(it.name) == words(said.name) }.singleOrNull()?.let { return said.copy(name = it.name) }
        if (said.name !in known.otherNames) PropertyNames.find(said.name, known.attributes.map { it.name })?.let { return said.copy(name = it) }
        if (said.unit == null) return said
        val dimension = Units.dimension(said.unit) ?: return said
        val same = known.attributes.filter { it.unit != null && Units.dimension(it.unit) == dimension && stem(it.name) == stem(said.name) }
        return same.singleOrNull()?.let { said.copy(name = it.name) } ?: said
    }

    /**
     * A name that belongs to another class. One kind of fuse says `time_delay: yes`, the next `fuse_action: Time-Delay`, and
     * under the wrong one the requirement is compared with nothing. It moves when the name is itself a value of exactly one
     * property of the class; otherwise a person has to look. A measured value is left to [mapped] and [unmapped], and a name
     * no class has is simply something the catalog does not describe.
     */
    private fun named(attributes: List<LineAttribute>, known: KnownClass?, reasons: MutableSet<ReviewReason>): List<LineAttribute> {
        if (known == null) return attributes
        return attributes.map { said ->
            if (said.unit != null || said.name !in allNames || said.name in known.otherNames || known.attributes.any { it.name == said.name }) return@map said
            val phrase = letters(said.name)
            val property = if (said.value != true && letters(said.value.toString()) != phrase) null
                else known.stating(phrase).filter { (name, _) -> known.attributes.any { it.name == name } }.groupBy({ it.first }, { it.second }).entries.singleOrNull()
            val taken = property != null && attributes.any { it.name == property.key && letters(it.value.toString()) != phrase }
            if (property == null || taken) { reasons += ATTRIBUTE_UNMAPPED; said } else said.copy(name = property.key, value = property.value.first())
        }
    }

    private fun letters(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }

    /** A measured value under a name the class lacks, while the class has an empty attribute of the same kind. */
    private fun unmapped(attribute: LineAttribute, all: List<LineAttribute>, known: KnownClass): Boolean {
        if (attribute.unit == null || known.attributes.any { it.name == attribute.name }) return false
        val dimension = Units.dimension(attribute.unit) ?: return false
        val filled = all.map { it.name }.toSet()
        return known.attributes.any { it.name !in filled && it.unit != null && Units.dimension(it.unit) == dimension }
    }

    /** A cited standard is also the class's `standard`, when it lists one and the row cites exactly one. */
    private fun standardAttribute(attributes: List<LineAttribute>, answer: AnswerLine, known: KnownClass?, evidence: String): List<LineAttribute> {
        if (known?.attributes?.none { it.name == "standard" } != false || attributes.any { it.name == "standard" }) return emptyList()
        val standard = answer.standards.filter { Grounding.isQuoted(it, evidence) }.distinct().singleOrNull() ?: return emptyList()
        return listOf(LineAttribute("standard", standard, confidence = 1.0, span = standard))
    }

    /**
     * V2 the other way round: every figure the row prints has to end up in something that was extracted. A dropped
     * "100 x 50 mm" is a requirement nobody will check a product against, and no check of what *was* returned sees it.
     */
    private fun hasUnreadFigure(answer: AnswerLine, attributes: List<LineAttribute>, brands: List<LineBrand>, rows: List<SourceRow>): Boolean {
        val used = attributes.mapNotNull { it.span } + answer.standards + answer.parts.map { it.span } +
            brands.flatMap { listOfNotNull(it.brand, it.series, it.span) } + listOfNotNull(answer.qty?.span, answer.inheritFrom)
        val left = rows.flatMap { row ->
            row.resolved.filterIndexed { i, _ -> row.roles.getOrNull(i) !in COUNTED_ELSEWHERE }
        }.joinToString(" | ").let { text -> rows.firstNotNullOfOrNull { it.itemNo }?.let { text.removePrefix(it) } ?: text }
        val read = used.flatMap { FIGURE.findAll(Grounding.normalize(it)).map { m -> m.value } }.toSet()
        return FIGURE.findAll(Grounding.normalize(left)).any { it.value !in read }
    }

    /** As a unit rather than as part of a longer word: the "a" of "available" is not amperes. */
    private fun unitPrinted(unit: String, text: String): Boolean =
        Regex("(?<![\\p{L}])${Regex.escape(unit)}(?![\\p{L}])").containsMatchIn(Grounding.normalize(text))

    private fun numberOf(text: String): BigDecimal? =
        SpecNumbers.parse(ValueNormalizer.latinDigits(text))?.takeIf { it.isFinite() }?.let(BigDecimal::valueOf)?.let(Quantities::sane)

    private fun canonical(attributes: List<LineAttribute>, known: KnownClass?, reasons: MutableSet<ReviewReason>): Map<String, Any> =
        attributes.associate { attribute ->
            val def = known?.attributes?.firstOrNull { it.name == attribute.name }
            attribute.name to canonicalValue(attribute, def, reasons)
        }

    private fun canonicalValue(attribute: LineAttribute, def: KnownAttribute?, reasons: MutableSet<ReviewReason>): Any {
        val number = attribute.value as? BigDecimal ?: return attribute.value
        val unit = attribute.unit
        // No definition says which unit to compare in, so the unit stays with the value.
        if (def == null) return if (unit == null) plain(number.toDouble()) else "$number $unit"

        fun convert(value: BigDecimal): Double {
            if (def.unit == null || unit == null) {
                if (def.unit != null) reasons += UNIT_UNPARSEABLE
                return value.toDouble()
            }
            return Units.convert(value.toDouble(), unit, def.unit) ?: value.toDouble().also { reasons += UNIT_MISMATCH }
        }
        val converted = convert(number)
        val outside = (def.min != null && converted < def.min.toDouble()) || (def.max != null && converted > def.max.toDouble())
        if (outside) reasons += VALUE_IMPLAUSIBLE
        // A range stays text: the matcher reads it as unverifiable, where either end alone would be a wrong requirement.
        val high = attribute.valueHi ?: return plain(converted)
        return "${plain(converted)}-${plain(convert(high))}"
    }

    private fun plain(value: Double): Any = if (value % 1.0 == 0.0 && value < 1e15) value.toLong() else value

    // ------------------------------------------------------------------ brands

    /**
     * Whether a substitute may be offered decides if a bid is valid, so the tender's own words decide it. A brand
     * with no such words is ambiguous and goes to a person, as does a reading only the model can vouch for.
     */
    private fun brands(answer: AnswerLine, evidence: String, reasons: MutableSet<ReviewReason>): List<LineBrand> {
        val named = answer.brands.filter { Grounding.isQuoted(it.brand, evidence) }
        if (named.isEmpty()) return emptyList()
        val allowed = when {
            NO_SUBSTITUTE.containsMatchIn(evidence) -> false
            SUBSTITUTE.containsMatchIn(evidence) -> true
            else -> {
                reasons += EQUAL_ALLOWED_AMBIGUOUS
                answer.equalAllowed?.takeIf { answer.equalSpan != null && Grounding.isQuoted(answer.equalSpan, evidence) }
            }
        }
        return named.map { brand ->
            brand.copy(
                equalAllowed = allowed,
                series = brand.series?.takeIf { Grounding.isQuoted(it, evidence) },
                span = brand.span?.takeIf { Grounding.isQuoted(it, evidence) } ?: brand.brand,
            )
        }
    }

    companion object {
        const val DEFAULT_CONFIDENCE_FLOOR = 0.7

        /** The name without words that add nothing: `poles` is `number_of_poles`, and `frame_designation` is `frame`. */
        internal fun words(name: String): List<String> = name.lowercase().split('_').let { all -> (all - FILLERS).ifEmpty { all } }

        /** The name without its unit: `static_pressure_in_wg` and `static_pressure_pa` are both `static_pressure`. */
        internal fun stem(name: String): String {
            val parts = name.split('_')
            val size = (minOf(3, parts.size - 1) downTo 1).firstOrNull { n ->
                val suffix = parts.takeLast(n)
                suffix.joinToString("_") in UNIT_SUFFIXES || Units.dimension(suffix.joinToString(" ")) != null
            } ?: 0
            return parts.dropLast(size).joinToString("_")
        }

        private val COUNTED_ELSEWHERE = setOf(ColumnRole.ITEM, ColumnRole.QTY, ColumnRole.UNIT, ColumnRole.PRICE)
        /** Not the 2 of mm2 or the 3 of m3/h: a digit straight after a letter is part of a unit or a code. */
        private val FIGURE = Regex("""(?<![\p{L}\d.,])\d+(?:[.,]\d+)*""")

        /** Not "size", "type" or "rating": those can tell two properties apart. */
        private val FILLERS = setOf("number", "of", "designation", "nominal", "value")

        /** Unit suffixes that are not spelled as a unit is printed. */
        private val UNIT_SUFFIXES = setOf("m3h", "in_wg", "mm2", "awg", "ls")
        private val COMPLETE_WITH = Regex("""\bcomplete\s+with\b|\bc/w\b|\bكامل(ة)?\s+مع""", RegexOption.IGNORE_CASE)

        private val NO_SUBSTITUTE = Regex(
            """no\s+(substitut\w*|equivalents?|equals?|alternatives?)|(substitut\w*|alternatives?|equivalents?)\s+(is|are|will)?\s*not\s+(be\s+)?(permitted|allowed|accepted)|لا\s+يقبل\s+(ال)?(بديل|بدائل)|دون\s+بديل|حصر(ا|اً|ًا)""",
            RegexOption.IGNORE_CASE,
        )
        private val SUBSTITUTE = Regex(
            """or\s+(an?\s+)?(approved\s+|similar\s+|other\s+)*(equal|equivalent|similar|alternative)\b|(acceptable|approved|accepted)\s+(makes?|brands?|manufacturers?)|[اأ]و\s+(ما\s+)?(يعادل|يكافئ|يماثل|مكافئ|مماثل|معادل)""",
            RegexOption.IGNORE_CASE,
        )
    }
}

/** Text addressed to whatever reads the document. It changes nothing; it is reported so that a person knows. */
object Injection {
    fun isAttempt(text: String): Boolean = ATTEMPT.containsMatchIn(text)

    private val ATTEMPT = Regex(
        """ignore\s+(all\s+|any\s+)?(the\s+)?(previous|prior|above|earlier)\s+(instructions?|prompts?)|disregard\s+(all\s+|the\s+)?(previous|prior|above)|you\s+are\s+now\s+(in|a|an)\b|^\s*(system|assistant)\s*[:,]|\b(automated|ai)\s+(reviewer|assistant|reader)\b|تجاهل\s+(جميع\s+|كل\s+)?التعليمات""",
        RegexOption.IGNORE_CASE,
    )
}

/** The item number printed on this row: its own column, or the start of a PDF line. */
val SourceRow.itemNo: String?
    get() = value(ColumnRole.ITEM)?.takeIf { it.length <= 20 && it.any(Char::isLetterOrDigit) }
        ?: if (roles.isNotEmpty()) null
        else LEADING_NUMBER.find(ValueNormalizer.latinDigits(cells.first().trim()))?.let { cells.first().trim().take(it.groupValues[1].length) }

private val LEADING_NUMBER = Regex("""^(\d{1,3}(?:\.\d{1,4}){1,5}[a-z]?)(?=\s|$)""")
