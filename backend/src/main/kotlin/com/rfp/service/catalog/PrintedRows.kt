package com.rfp.service.catalog

import com.rfp.dto.ParsedProduct
import com.rfp.service.AttributeSchemaService
import com.rfp.service.SpecNumbers
import java.math.BigDecimal
import kotlin.math.abs
import kotlin.math.max

/**
 * Holds what a model read of a product against the row the product stands in.
 *
 * The text of a page does not keep its tables in line: currents and prices come away from their order codes, and a model
 * then guesses which belong together. It reads every code and every figure, and pairs them wrongly. The page itself knows:
 * a code and its figures stand at the same height, or in cells the drawn lines put beside each other.
 *
 * Nothing here knows a maker's layout. A property is looked for in the column whose heading names it or states its unit, and
 * only a value that is printed in that very column, for another row, is replaced. A value from anywhere else is left alone:
 * it may be converted, or come from a heading.
 */
internal class PrintedRows(private val pages: PrintedPages) {
    /** [from] is null for a value the model did not give. */
    data class Change(val code: String, val property: String, val from: Any?, val to: Any)
    data class Checked(val products: List<ParsedProduct>, val changes: List<Change>)

    fun check(products: List<ParsedProduct>, parts: List<Pair<Int, String>>): Checked {
        val found = mutableListOf<Found>()
        for ((number, text) in parts) {
            val page = pages.page(number) ?: continue
            // A code in a footnote is in no row.
            val placed = products.indices.mapNotNull { i -> page.place(products[i])?.takeIf { (page.height(it.x, it.y) ?: HEADING) < HEADING }?.let { Placed(i, it) } }
            val tables = tables(page, placed, lines(text, placed))
            // A model takes a value from the table above or beside as easily as from the next row.
            val printed = tables.flatMap { it.all + it.legendColumns }.groupBy({ it.heading.key }, { it.numbers }).mapValues { it.value.flatten().toSet() }
            tables.forEach { t -> t.columns.forEach { mine -> found += figures(t, mine, products, printed) + words(t, mine, products) + titles(t, mine, products, tables) + prices(t, mine, products, printed) } }
        }
        // A code can be printed on two pages, with two prices. What one of them confirms is not wrong.
        val right = found.filter { it.fix == null }.map { it.index to it.property }.toSet()
        val fixes = found.filter { it.fix != null && (it.index to it.property) !in right }.distinctBy { it.index to it.property }.groupBy { it.index }
        val changes = mutableListOf<Change>()
        val checked = products.mapIndexed { i, p ->
            val own = fixes[i] ?: return@mapIndexed p
            own.forEach { changes += Change(it.code, it.property, it.fix!!.from, it.fix.to) }
            val price = own.firstOrNull { it.property == PRICE }?.fix
            rewritten(p, own.filter { it.property != PRICE }.map { it.fix!! }, own.flatMap { it.row }.distinct()).let { if (price == null) it else it.copy(price = price.to as BigDecimal, currency = p.currency ?: price.unit) }
        }
        return Checked(checked, changes)
    }

    /** The line each code stands in in the text the model was given. */
    private fun lines(text: String, placed: List<Placed>): Map<PrintedWord, Line> {
        val codes = placed.associate { PrintedCodes.normal(it.word.text) to it.word }
        return buildMap { text.lineSequence().forEach { line -> line.split(SPACE).forEach { t -> codes[PrintedCodes.normal(t)]?.let { putIfAbsent(it, Line(line)) } } } }
    }

    /** What else stands in the line of a code. */
    private class Line(text: String) {
        private val words = text.split(SPACE).filter { PrintedCodes.of(it).isEmpty() }
        private val signs = words.map(PrintedCodes::normal).filter { it.isNotEmpty() }
        private val figures = (words + words.zipWithNext { a, b -> "$a $b" }).mapNotNull { figure(it.trimEnd('"', ','))?.first }

        fun says(cell: String): Boolean = figure(cell)?.let { says(it.first) } ?: cell.split(SPACE).map(PrintedCodes::normal).filter { it.isNotEmpty() }.let { it.isNotEmpty() && it.all(signs::contains) }
        fun says(v: Double): Boolean = figures.any { same(it, v) }
    }

    /** What the page says about one property of a product; without a [fix] it says the same as the model. */
    private class Found(val index: Int, val code: String, val property: String, val row: List<String>, val fix: Fix?)

    private data class Placed(val index: Int, val word: PrintedWord)
    private data class Fix(val property: String, val from: Any?, val to: Any, val unit: String?, val label: Pair<String, String>? = null)

    // ── Which value belongs to which row ─────────────────────

    /** Something printed that gives each code of a column one value. */
    private class Source(val score: Int, private val values: Set<Double>, val named: Boolean, val column: Column?, val at: (PrintedWord) -> Double?, val label: (Double) -> String? = { null }) {
        fun has(v: Double) = values.any { same(it, v) }
    }

    private fun figures(table: Table, mine: List<Placed>, products: List<ParsedProduct>, printed: Map<String, Set<Double>>): List<Found> {
        fun figure(p: Placed, name: String) = products[p.index].attributes[name]?.takeIf { it !is Boolean }?.let(SpecNumbers::parse)
        if (!table.isRuled(mine)) return emptyList()
        val stated = mine.flatMap { p -> products[p.index].attributes.keys }.distinct().filter { it !in IDENTIFIERS }.associateWith { name -> mine.mapNotNull { p -> figure(p, name)?.let { p to it } } }.filterValues { it.isNotEmpty() }
        class Match(val name: String, val source: Source, val agree: Double)
        val matches = stated.mapNotNull { (name, mineSaid) ->
            // A model can be wrong about all of one column of codes; a heading that is the property's own name is judged by the whole table.
            val everyone = table.columns.flatten().mapNotNull { p -> figure(p, name)?.let { p to it } }
            val fit = table.sources(name, mine.first().word, printed).filter { s ->
                val said = if (s.named) everyone else mineSaid
                val cells = said.mapNotNull { (p, _) -> s.at(p.word) }.distinct()
                said.count { (_, v) -> s.has(v) } >= said.size * (if (s.named) HALF else MOST) && !(said.size >= FEW && cells.size >= FEW && said.distinctBy { it.second }.size == 1)
            }.map { s -> val said = if (s.named) everyone else mineSaid; Match(name, s, said.count { (p, v) -> s.at(p.word)?.let { same(it, v) } == true } / said.size.toDouble()) }
            val best = fit.filter { m -> m.source.score == fit.maxOf { it.source.score } }
            // The unit alone does not tell two columns of millimetres apart; the rows that were read right do.
            best.maxByOrNull { it.agree }?.takeIf { (best.size == 1 || it.agree >= HALF) && (it.agree >= MOST || table.isTorn(mine, it.source)) }
        }
        return matches.filter { m ->
            // One column is one property. Two names for it are fine as long as they say the same.
            val said = stated.getValue(m.name)
            matches.none { o -> o !== m && o.source === m.source && (o.source.score > m.source.score || o.agree > m.agree) && said.count { (p, v) -> figure(p, o.name)?.let { same(it, v) } == true } * 5 < said.size * 4 }
        }.flatMap { m ->
            val torn = table.isTorn(mine, m.source)
            // Only a table that came apart altogether can have hidden a value from the model.
            val bare = torn && table.isTorn(mine)
            mine.mapNotNull { p ->
                val old = products[p.index].attributes[m.name]
                val right = m.source.at(p.word) ?: return@mapNotNull null
                val was = figure(p, m.name)
                val fix = when {
                    old == null -> if (!bare || stated.getValue(m.name).size * 2 < mine.size) return@mapNotNull null else Fix(m.name, null, plain(right), null)
                    was == null -> return@mapNotNull null
                    same(was, right) -> null
                    // The text beside the code says so, and no other column of its row accounts for that.
                    table.line(p.word)?.says(was) == true && !(m.agree >= MOST && table.accounts(p.word, was, m.source)) -> return@mapNotNull null
                    // Where the text kept the rows together, it has to say the same as the page.
                    !torn && table.line(p.word)?.says(right) != true -> return@mapNotNull null
                    m.source.has(was) || m.source.named && m.agree >= HALF -> Fix(m.name, old, plain(right), Heading.unit(m.name), m.source.label(was)?.let { a -> m.source.label(right)?.let { b -> a to b } })
                    else -> return@mapNotNull null
                }
                Found(p.index, p.word.text, m.name, table.row(p.word), fix)
            }
        }
    }

    /** The same for a property in words, such as the frame a breaker belongs to. */
    private fun words(table: Table, mine: List<Placed>, products: List<ParsedProduct>): List<Found> =
        if (!table.isRuled(mine)) emptyList() else texts(mine, products).flatMap { (name, said) ->
            val column = table.named(name, mine.first().word)
            if (column == null || !table.isTorn(mine) { column.cell(it)?.text } || said.count { (_, v) -> column.cells.any { holds(it.text, v) } } * 5 < said.size * 4 ||
                // Running text beside a table is no column of it.
                column.cells.count { c -> said.any { (_, v) -> holds(c.text, v) } } * 5 < column.cells.size * 4) return@flatMap emptyList()
            val cells = said.associate { (p, _) -> p.index to column.cell(p.word) }
            said.mapNotNull { (p, v) ->
                val cell = cells[p.index]?.takeIf { it.text.any(Char::isLetter) } ?: return@mapNotNull null
                if (!holds(cell.text, v) && table.line(p.word)?.says(v) == true) return@mapNotNull null
                if (!holds(cell.text, v) && column.cells.none { holds(it.text, v) }) return@mapNotNull null
                // As the model wrote it for a neighbour in the same cell.
                val usual = said.filter { (q, w) -> cells[q.index]?.text == cell.text && holds(cell.text, w) }.groupingBy { it.second }.eachCount().maxByOrNull { it.value }?.key
                Found(p.index, p.word.text, name, table.row(p.word), if (holds(cell.text, v)) null else Fix(name, v, usual ?: cell.text, null))
            }
        }

    /** What stands over a column of codes ("A1B 125") belongs to all of it, and to no other column. */
    private fun titles(table: Table, mine: List<Placed>, products: List<ParsedProduct>, tables: List<Table>): List<Found> =
        if (!table.isRuled(mine) || !table.isTorn(mine)) emptyList() else texts(mine, products).flatMap { (name, said) ->
            said.mapNotNull { (p, v) -> table.titled(v, p.word, tables)?.let { Found(p.index, p.word.text, name, table.row(p.word), Fix(name, v, it, null)) } }
        }

    private fun texts(mine: List<Placed>, products: List<ParsedProduct>): Map<String, List<Pair<Placed, String>>> =
        mine.flatMap { p -> products[p.index].attributes.keys }.distinct().filter { it !in IDENTIFIERS }.associateWith { name ->
            mine.mapNotNull { p -> (products[p.index].attributes[name] as? String)?.takeIf { SpecNumbers.parse(it) == null && it.any(Char::isLetter) && PrintedCodes.normal(it).isNotEmpty() }?.let { p to it } }
        }.filterValues { it.isNotEmpty() }

    private fun prices(table: Table, mine: List<Placed>, products: List<ParsedProduct>, printed: Map<String, Set<Double>>): List<Found> {
        val said = mine.mapNotNull { p -> products[p.index].price?.let { p to it.toDouble() } }
        if (said.isEmpty() || !table.isRuled(mine)) return emptyList()
        val column = table.all.filter { it.x0 > mine.maxOf { p -> p.word.x1 } && it.x0 < table.nextCodes(mine.first().word) }
            .filter { c -> said.count { (_, v) -> printed[c.heading.key].orEmpty().any { same(it, v) } } * 5 >= said.size * 4 && said.any { (_, v) -> c.numbers.any { same(it, v) } } }
            .maxByOrNull { c -> said.count { (p, v) -> c.number(p.word)?.let { same(it, v) } == true } } ?: return emptyList()
        val currency = said.map { products[it.first.index].currency }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        return mine.mapNotNull { p ->
            val right = column.number(p.word) ?: return@mapNotNull null
            val old = products[p.index].price
            if (old != null && !same(old.toDouble(), right) && printed[column.heading.key].orEmpty().none { same(it, old.toDouble()) }) return@mapNotNull null
            Found(p.index, p.word.text, PRICE, emptyList(), if (old != null && same(old.toDouble(), right)) null else Fix(PRICE, old, BigDecimal.valueOf(right).stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it }, currency))
        }
    }

    /** A model repeats a figure in the name ("3-Pole Circuit Breaker 160A") and in other texts, and those would go on saying the old one. */
    private fun rewritten(p: ParsedProduct, fixes: List<Fix>, row: List<String>): ParsedProduct {
        if (fixes.isEmpty()) return p
        // "XT2 160": the size of a frame, not a figure of its own.
        val sizes = row.filter { figure(it) == null }.flatMap { cell -> NUMBERS.findAll(cell).mapNotNull { it.value.replace(",", "").toDoubleOrNull() } }
        val swaps = fixes.mapNotNull { f ->
            val old = f.from ?: return@mapNotNull null
            val number = SpecNumbers.parse(old) ?: return@mapNotNull Swap(Regex("(?<![A-Za-z0-9])${Regex.escape(old.toString())}(?![A-Za-z0-9])")) { f.to.toString() }
            val unit = f.unit?.let { "\\s?-?${Regex.escape(if (it == "pct") "%" else it)}(?![A-Za-z])" }
                ?: Heading.words(f.property).firstOrNull { it.length >= 4 }?.let { "\\s?-?(?:$it|${it.removeSuffix("s")}|P(?![A-Za-z]))" } ?: return@mapNotNull null
            val letter = f.label?.let { "((?<![A-Za-z0-9])${Regex.escape(it.first)}\\s)?" } ?: "()"
            Swap(Regex("$letter(?<![\\d.,])${Regex.escape(plain(number).toString())}(?=$unit)", RegexOption.IGNORE_CASE)) { m ->
                (if (m.groupValues[1].isEmpty()) "" else "${f.label!!.second} ") + if (f.unit != null && sizes.any { same(it, number) }) "${plain(number)} ${f.to}" else f.to
            }
        }
        // "... LS/I H", where the letter alone stands for the breaking capacity.
        val letters = fixes.mapNotNull { it.label }.distinct().filter { (a, _) -> swaps.none { s -> s.old.findAll(p.name).any { it.value.startsWith("$a ") } } }
            .map { (a, b) -> Swap(Regex("(?<![A-Za-z0-9/.-])${Regex.escape(a)}(?![A-Za-z0-9/.-])")) { b } }
        // In one pass over the old text, so that no new figure is taken for an old one.
        fun swap(text: String, swaps: List<Swap>): String {
            val out = StringBuilder()
            var at = 0
            swaps.flatMap { s -> s.old.findAll(text).map { it to s.new(it) } }.sortedBy { it.first.range.first }.forEach { (m, new) ->
                if (m.range.first >= at) { out.append(text, at, m.range.first).append(new); at = m.range.last + 1 }
            }
            return out.append(text.substring(at)).toString()
        }
        val fixed = fixes.associate { it.property to it.to }
        return p.copy(name = swap(p.name, swaps + letters), attributes = p.attributes.mapValues { (k, v) -> if (k !in fixed && k !in IDENTIFIERS && v is String) swap(v, swaps) else v } + fixed)
    }

    private class Swap(val old: Regex, val new: (MatchResult) -> String)

    // ── The page as tables ───────────────────────────────────

    /** The codes under one heading line. Several columns of them can share the columns to their left. */
    private fun tables(page: PrintedPage, placed: List<Placed>, lines: Map<PrintedWord, Line>): List<Table> {
        val codes = placed.map { it.word }.toSet()
        val headed = placed.groupBy { p ->
            page.words.filter { it.y < p.word.y - LINE && it.x0 < p.word.x1 && it.x1 > p.word.x0 && it !in codes && it.text.any(Char::isLetter) && PrintedCodes.of(it.text).isEmpty() && it.text.length > 1 }.maxOfOrNull { it.y }
        }.filterKeys { it != null }.mapKeys { it.key!! }.toSortedMap()
        val tables = mutableListOf<Pair<Double, MutableList<Placed>>>()
        headed.forEach { (y, mine) -> tables.lastOrNull()?.takeIf { y - it.first < LINE }?.second?.addAll(mine) ?: tables.add(y to mine.toMutableList()) }
        return tables.runningFold(null as Table?) { above, (y, mine) -> Table(page, mine, y, above, lines) }.filterNotNull()
    }

    private class Table(private val page: PrintedPage, placed: List<Placed>, private val heading: Double, private val above: Table?, private val lines: Map<PrintedWord, Line>) {
        /** Codes that stand under each other, from left to right. */
        val columns: List<List<Placed>> = clusters(placed) { it.word }
        private val codes = placed.map { it.word }.toSet()
        private val top = placed.minOf { it.word.y }
        private val bottom = placed.maxOf { it.word.y }
        val all: List<Column> = columnsOf(page, codes, top, bottom, top - heading + HEADING)
        private val legend: Pair<Map<Int, PrintedWord>, List<Column>>? by lazy { legend() }

        fun nextCodes(code: PrintedWord): Double = columns.map { c -> c.minOf { it.word.x0 } }.filter { it > code.x1 }.minOrNull() ?: Double.MAX_VALUE

        /** Another column of the row says [v]. */
        fun accounts(code: PrintedWord, v: Double, source: Source): Boolean = all.any { c -> c.heading.key != source.column?.heading?.key && c.number(code)?.let { same(it, v) } == true }

        fun line(code: PrintedWord): Line? = lines[code]

        fun row(code: PrintedWord): List<String> = all.mapNotNull { it.cell(code)?.text }

        /** Codes stand at the end of their rows or at the start. With figures before the outermost code, what comes after the last one is a neighbour's. */
        private val first = columns.first().minOf { it.word.x0 }
        private val codesLast = all.any { it.x1 < first }

        /** Side by side, two tables have a column of the same name each. */
        private fun nearest(same: List<Column>, code: PrintedWord): Column? =
            if (codesLast) same.filter { it.x1 < code.x0 }.maxByOrNull { it.x1 } else same.filter { it.x0 > code.x1 && it.x0 < nextCodes(code) }.minByOrNull { it.x0 }

        /** Lines are drawn between the codes, so each of them has a row of its own. */
        fun isRuled(codes: List<Placed>): Boolean = codes.map { it.word }.distinct().let { all ->
            all.count { c -> (page.above(c.x, c.y) ?: return@count false).let { top -> (page.below(c.x, c.y) ?: return@count false).let { bottom -> all.none { it !== c && it.y > top && it.y < bottom } && bottom - top < HEADING } } } * 5 >= all.size * 4
        }

        /**
         * The text parted [value] from the codes, so the model had to guess whose it is. Where code and value stand in one line
         * it had no reason to, and a difference means that the column was not understood here.
         */
        fun isTorn(codes: List<Placed>, value: (PrintedWord) -> String?): Boolean {
            val told = codes.map { it.word }.distinct().mapNotNull { c -> value(c)?.let { v -> lines[c]?.let { !it.says(v) } } }
            return told.isNotEmpty() && told.count { it } * 5 >= told.size * 4
        }

        fun isTorn(codes: List<Placed>, source: Source): Boolean = if (source.column == null) isTorn(codes) else isTorn(codes) { source.column.cell(it)?.text }

        /** The same for everything to the left of the codes, where a value is told by what stands over them. */
        fun isTorn(codes: List<Placed>): Boolean = all.filter { it.x1 < codes.first().word.x0 }.let { left -> left.isNotEmpty() && left.all { c -> codes.none { p -> c.cell(p.word)?.text.let { it != null && (it.length > 1 || it[0].isDigit()) } } || isTorn(codes) { code -> c.cell(code)?.text?.takeIf { it.length > 1 || it[0].isDigit() } } } }

        val legendColumns: List<Column> get() = legend?.second.orEmpty()

        /** What stands over [code] where [text] stands over another column of codes on the page, or null. */
        fun titled(text: String, code: PrintedWord, tables: List<Table>): String? {
            val own = over[at(code)].map { it.text }
            if (own.any { holds(it, text) }) return null
            return tables.flatMap { it.over }.firstNotNullOfOrNull { o -> o.indexOfFirst { it.text == text }.takeIf { it >= 0 } }?.let(own::getOrNull)
        }

        private fun at(code: PrintedWord) = columns.indexOfFirst { c -> c.any { it.word.x0 < code.x1 && it.word.x1 > code.x0 } }

        fun named(name: String, code: PrintedWord): Column? = all.filter { it.heading.isJust(name) }.groupBy { it.heading.text }.values.singleOrNull()?.let { nearest(it, code) }

        private val known = mutableMapOf<Any, Source>()
        fun sources(name: String, code: PrintedWord, printed: Map<String, Set<Double>>): List<Source> {
            val unit = Heading.unit(name)
            val at = at(code)
            val own = all.groupBy { it.heading.text }.values.mapNotNull { same ->
                val score = same.first().score(name, unit).takeIf { it > 0 } ?: return@mapNotNull null
                val column = nearest(same, code) ?: return@mapNotNull null
                known.getOrPut(column to score) { Source(score, printed[column.heading.key].orEmpty(), column.heading.isJust(name), column, column::number) }
            }
            val titled = figures.takeIf { t -> t.size > 1 && t.all { it.isNotEmpty() } }?.let { t ->
                val here = t[at].firstOrNull { it.second == unit } ?: return@let null
                known.getOrPut("title $at $unit") { Source(1, t.flatMap { x -> x.filter { it.second == unit }.map { it.first } }.toSet(), false, null, { here.first }) }
            }
            val listed = legend?.let { (labels, columns) ->
                columns.mapNotNull { c -> c.score(name, unit).takeIf { it > 0 }?.let { score ->
                    known.getOrPut(Triple(c, score, at)) { Source(score, printed[c.heading.key].orEmpty(), false, null, { labels[at]?.let(c::number) }, { v -> labels.values.singleOrNull { l -> c.number(l)?.let { same(it, v) } == true }?.text }) }
                } }
            }.orEmpty()
            return own + listOfNotNull(titled) + listed
        }

        /** What stands over each column of codes: "N", or "A1B 125" and "Icu = 18 kA". */
        val over: List<List<PrintedWord>> by lazy {
            val own = columns.map { c ->
                val x0 = c.minOf { it.word.x0 } - 5; val x1 = minOf(nextCodes(c.first().word), all.filter { it.x0 > x0 }.maxOfOrNull { it.x1 } ?: c.maxOf { it.word.x1 }) + 5
                phrases(page.words.filter { it.y < heading - LINE && it.y > maxOf(heading - OVER, (above?.bottom ?: 0.0) + LINE) && it.x0 >= x0 && it.x1 <= x1 }).sortedByDescending { it.y }
            }
            // Printed once over two tables with the same columns, it is for both.
            if (own.any { o -> o.any { isLabel(it.text) || TITLE.containsMatchIn(it.text) } }) own else above?.takeIf { it.columns.size == columns.size && it.columns.zip(columns).all { (a, b) -> abs(a.first().word.x0 - b.first().word.x0) < LINE } }?.over ?: own
        }
        private val figures: List<List<Pair<Double, String>>> by lazy { over.map { t -> t.mapNotNull { TITLE.find(it.text)?.let { m -> m.groupValues[1].toDouble() to m.groupValues[2].lowercase() } }.filter { it.second in Heading.UNITS } } }

        /** A small table on the same page that says what the letters over the columns mean. */
        private fun legend(): Pair<Map<Int, PrintedWord>, List<Column>>? {
            val labels = over.map { o -> o.firstOrNull { isLabel(it.text) }?.text ?: return null }
            if (labels.size < 2 || labels.distinct().size != labels.size) return null
            val block = page.words.filter { it.text in labels && it.y < heading - OVER / 2 }.groupBy { Math.round(it.x0 / 3) }.values.flatMap { split(it.sortedBy { w -> w.y }) }
                .filter { b -> b.size == labels.size && b.map { it.text }.toSet() == labels.toSet() }.maxByOrNull { b -> b.maxOf { it.y } } ?: return null
            val columns = columnsOf(page, block.toSet(), block.first().y, block.last().y, OVER)
            return labels.withIndex().associate { (i, l) -> i to block.first { it.text == l } } to columns
        }

        private fun split(words: List<PrintedWord>): List<List<PrintedWord>> = words.fold(mutableListOf<MutableList<PrintedWord>>()) { out, w -> out.apply { if (isEmpty() || w.y - last().last().y > HEADING) add(mutableListOf(w)) else last() += w } }
    }

    private class Column(private val page: PrintedPage, val cells: List<PrintedWord>, val heading: Heading) {
        val x0 = cells.minOf { it.x0 }
        val x1 = cells.maxOf { it.x1 }
        private val unit = cells.mapNotNull { figure(it.text)?.second }.takeIf { it.size * 2 > cells.size }?.distinct()?.singleOrNull()
        val numbers: List<Double> = cells.mapNotNull { figure(it.text)?.first }

        fun number(code: PrintedWord): Double? = cell(code)?.let { figure(it.text)?.first }

        /** What the row of [code] says here; null when that is empty or cannot be told. */
        fun cell(code: PrintedWord): PrintedWord? = found.getOrPut(code) { listOfNotNull(find(code)) }.firstOrNull()
        private val found = mutableMapOf<PrintedWord, List<PrintedWord>>()

        private fun find(code: PrintedWord): PrintedWord? {
            val top = page.above(code.x, code.y) ?: return null
            val bottom = page.below(code.x, code.y) ?: return null
            val beside = cells.filter { it.y > top && it.y < bottom }
            if (beside.isNotEmpty()) return beside.singleOrNull()
            // One cell beside several rows: it is taller than the row of the code.
            val around = cells.filter { c -> (page.above(c.x, c.y) ?: return@filter false) < code.y && (page.below(c.x, c.y) ?: return@filter false) > code.y }
            return around.singleOrNull()?.takeIf { page.height(it.x, it.y)!! > TALLER * (bottom - top) }
        }

        fun score(name: String, unit: String?): Int {
            val printed = heading.unit ?: this.unit
            if (unit != null && printed != null && unit != printed) return 0
            return 2 * heading.shared(name) + if (unit != null && unit == printed) 1 else 0
        }
    }

    private class Heading(val text: String) {
        val key = text.lowercase().filter { it.isLetterOrDigit() }
        private val words = text.lowercase().replace(BRACKET, " ").split(Regex("[^a-z]+")).filter { it.length > 1 && it !in EMPTY && it !in UNITS }
        val unit: String? = (BRACKET.findAll(text).map { it.groupValues[1] }.lastOrNull() ?: text.trim().split(Regex("\\s+")).last()).let { if (it == "%") "pct" else it.lowercase() }.takeIf { it in UNITS }

        /** How many words of the property's name stand in the heading, when either says all that the other does. */
        fun shared(name: String): Int {
            val own = words(name)
            val both = own.count { w -> words.any { alike(it, w) } }
            return if (both == own.size || words.all { w -> own.any { alike(it, w) } }) both else 0
        }

        fun isJust(name: String): Boolean = words(name).let { own -> own.isNotEmpty() && own.size == words.size && shared(name) == own.size }

        private fun alike(a: String, b: String) = a == b || minOf(a.length, b.length) >= 3 && (a.startsWith(b) || b.startsWith(a))

        companion object {
            val UNITS = AttributeSchemaService.UNIT_SUFFIXES.keys + setOf("ka", "kva", "va", "nm", "bar", "ohm")
            private val BRACKET = Regex("""[(\[]\s*([A-Za-z%°µ]+)\s*[)\]]""")
            private val EMPTY = setOf("rated", "nominal", "number", "of", "no", "the", "at", "max", "min", "value")
            fun unit(name: String): String? = name.lowercase().split('_').drop(1).lastOrNull { it in UNITS }
            fun words(name: String): List<String> = name.lowercase().split('_').filter { it.length > 1 && it !in EMPTY && it !in UNITS && it.all(Char::isLetter) }
        }
    }

    private companion object {
        /** Points: words this close in height are on one line. */
        const val LEVEL = 3.0
        const val LINE = 5.0
        /** How far over the first row the headings of its columns reach. */
        const val HEADING = 25.0
        const val OVER = 40.0
        const val GAP = 4.5
        const val LABEL = 3
        const val FEW = 4
        const val HALF = 0.5
        const val MOST = 0.8
        /** How much taller than a row a cell is that stands beside two. */
        const val TALLER = 1.5
        const val PRICE = "price"
        val IDENTIFIERS = AttributeSchemaService.IDENTIFIER_KEYS
        val SPACE = Regex("""\s+""")
        val NUMBERS = Regex("""\d+(?:[.,]\d+)*""")
        val TITLE = Regex("""[=:]\s*(\d+(?:\.\d+)?)\s*([A-Za-z]+)$""")
        val FIGURE = Regex("""([\d.,/⁄\s-]*\d)\s*([A-Za-z%]*)\s*[*†]*""")
        val THOUSANDS = Regex("""\d{1,3}(?:,\d{2,3})*,\d{3}(?:\.\d+)?""")

        fun isLabel(text: String) = text.length <= LABEL && text.all(Char::isLetterOrDigit)
        fun same(a: Double, b: Double) = abs(a - b) <= 1e-6 * max(abs(a), abs(b))
        fun plain(v: Double): Any = if (v == Math.rint(v) && abs(v) < 1e9) v.toInt() else v
        fun holds(cell: String, value: String) = PrintedCodes.normal(value) in PrintedCodes.normal(cell)

        /** A cell that is one number, with its unit if it states one. "3P" is three poles. */
        fun figure(text: String): Pair<Double, String?>? {
            val m = FIGURE.matchEntire(text.trim()) ?: return null
            val unit = m.groupValues[2].lowercase().let { if (it == "%") "pct" else it }
            if (unit.isNotEmpty() && unit != "p" && unit !in Heading.UNITS) return null
            val number = m.groupValues[1].let { if (THOUSANDS.matches(it)) it.replace(",", "") else it }
            return SpecNumbers.parse(number)?.let { it to unit.takeIf { u -> u in Heading.UNITS } }
        }

        fun phrases(words: List<PrintedWord>): List<PrintedWord> {
            val out = mutableListOf<PrintedWord>()
            words.filter { it.text.any { c -> c.isLetterOrDigit() || c == '%' } || it.text in setOf("=", "-", "–") }.sortedBy { it.x0 }.forEach { w ->
                val i = out.indexOfLast { abs(it.y - w.y) <= LEVEL && w.x0 - it.x1 < GAP && w.x0 >= it.x0 }
                if (i < 0) out += w else out[i] = PrintedWord(out[i].text + (if (w.x0 - out[i].x1 > 0.5) " " else "") + w.text, out[i].x0, max(out[i].x1, w.x1), out[i].y)
            }
            return out
        }

        fun <T> clusters(items: List<T>, word: (T) -> PrintedWord): List<List<T>> {
            val out = mutableListOf<MutableList<T>>()
            var end = 0.0
            items.sortedBy { word(it).x0 }.forEach { i -> if (out.isEmpty() || word(i).x0 >= end) { out += mutableListOf(i); end = word(i).x1 } else { out.last() += i; end = max(end, word(i).x1) } }
            return out
        }

        /** The columns beside [codes], each with the words over it. */
        fun columnsOf(page: PrintedPage, codes: Set<PrintedWord>, top: Double, bottom: Double, reach: Double): List<Column> {
            val inside = page.words.filter { it !in codes && it.y > top - LINE && it.y < bottom + LINE && codes.none { c -> it.x0 < c.x1 && it.x1 > c.x0 } }
            val over = page.words.filter { it.y <= top - LINE && it.y > top - reach }
            return clusters(phrases(inside)) { it }.map { cells ->
                val x0 = cells.minOf { it.x0 } - 2; val x1 = cells.maxOf { it.x1 } + 2; val x = (x0 + x1) / 2
                val lines = phrases(over).filter { it.x0 < x1 && it.x1 > x0 }.groupBy { Math.round(it.y / 2) }.toSortedMap(compareByDescending { it }).values.toList()
                val mine = mutableListOf<List<PrintedWord>>()
                for (line in lines) {
                    val last = mine.lastOrNull()?.first()?.y
                    if (last != null && (last - line.first().y > 16 || page.rules.any { it.crosses(x) && it.y < last && it.y > line.first().y })) break
                    mine += line
                }
                Column(page, cells, Heading(mine.reversed().joinToString(" ") { l -> l.joinToString(" ") { it.text } }))
            }
        }
    }
}
