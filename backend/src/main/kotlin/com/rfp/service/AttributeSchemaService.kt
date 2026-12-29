package com.rfp.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.rfp.domain.AttributeAlias
import com.rfp.domain.AttributeDef
import com.rfp.dto.AttributeMeta
import com.rfp.dto.AttributeSample
import com.rfp.dto.AttributeUsage
import com.rfp.dto.DuplicateGroup
import com.rfp.dto.ValueUsage
import com.rfp.repository.AttributeAliasRepository
import com.rfp.repository.AttributeDefRepository
import com.rfp.repository.ProductClassRepository
import com.rfp.repository.ProductRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Instant
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * Keeps each class's [AttributeDef]s in line with the specs its products actually carry.
 *
 * Definitions were created once, from the first few products of a class, so later specs had none
 * (the matcher then reports them UNVERIFIABLE) and datatypes/units were guessed. This:
 * - adds a definition for every spec on at least [MIN_SHARE] of the class's products
 *   (datatype from the stored values, unit from the key suffix, label + matchOp from one LLM call per class);
 * - corrects a definition whose datatype or unit contradicts the data (its matchOp is kept);
 * - removes definitions for identifiers (item numbers, mpn, links), which are not requirements.
 */
@Service
class AttributeSchemaService(
    private val productClassRepo: ProductClassRepository,
    private val attrDefRepo: AttributeDefRepository,
    private val productRepo: ProductRepository,
    private val llmService: LlmService,
    private val aliasRepo: AttributeAliasRepository? = null
) {
    data class SyncResult(
        val added: Int = 0, val fixed: Int = 0, val removed: Int = 0, val merged: Int = 0, val values: Int = 0
    ) {
        operator fun plus(o: SyncResult) =
            SyncResult(added + o.added, fixed + o.fixed, removed + o.removed, merged + o.merged, values + o.values)
    }

    private val log = LoggerFactory.getLogger(javaClass)
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }

    /** Admin action: sync every class and look for duplicate spec names and value spellings in each. */
    fun syncAll(): SyncResult = syncClasses(productClassRepo.findAll().map { it.id }, alwaysMerge = true)

    /**
     * After an import: sync the touched classes, and look for duplicate spec names only in classes that just
     * gained definitions (a new name is when a duplicate can appear). Value spellings are checked in every touched
     * class, since any import can bring a new spelling. Classes that changed are synced again.
     *
     * [imported]: the products the import wrote. The names and spellings of all others are kept: another supplier's catalog
     * must not rewrite this one's products, nor the lines of tenders read before. Null when an administrator asks for it.
     */
    fun syncClasses(classIds: Collection<Long>, alwaysMerge: Boolean = false, imported: Set<Long>? = null): SyncResult =
        classIds.distinct().fold(SyncResult()) { acc, id ->
            // One class must not cost the others their definitions: an import touches dozens of classes, and a
            // failure here used to abandon every class after it.
            acc + try {
                normalizeAccessorySpecs(id)
                val synced = syncClass(id, imported)
                val merged = if (alwaysMerge || synced.added > 0) mergeUntilStable(id, imported) else 0
                val values = mergeValueSpellings(id, imported)
                val resynced = if (merged + values > 0) syncClass(id, imported) else SyncResult()
                synced + resynced + SyncResult(merged = merged, values = values)
            } catch (e: Exception) {
                log.warn("Attribute sync for class {} failed, continuing with the rest: {}", id, e.message)
                SyncResult()
            }
        }

    /** The LLM can miss a group in one pass; repeat until a pass merges nothing (at most [MAX_MERGE_PASSES]). */
    fun mergeUntilStable(classId: Long, imported: Set<Long>? = null): Int {
        var total = 0
        repeat(MAX_MERGE_PASSES) {
            val merged = mergeDuplicates(classId, imported)
            if (merged == 0) return total
            total += merged
        }
        return total
    }

    /**
     * Merges spec keys of one class that are the same spec under different names ("phase"/"phases") into the
     * canonical key: moves alias values on every product, translates value spellings, removes the alias
     * definitions and records the aliases for [canonicalize]. The LLM proposes groups; a group is vetoed when its
     * keys disagree on any product that carries both, because then they are different specs. Returns groups merged.
     */
    fun mergeDuplicates(classId: Long, imported: Set<Long>? = null): Int {
        val aliasRepo = aliasRepo ?: return 0
        val productClass = productClassRepo.findById(classId).orElse(null) ?: return 0
        val defs = attrDefRepo.findByProductClassId(classId).filterNot { isIdentifier(it.name) }
        if (defs.size < 2) return 0
        val products = productRepo.findByProductClassId(classId)
        val working = products.associate { p -> p.id to readAttributes(p.attributes).toMutableMap() }

        val usage = defs.map { d ->
            val seen = working.values.mapNotNull { it[d.name] }
            AttributeUsage(d.name, seen.size, seen.map { it.toString() }.distinct().take(SAMPLES_PER_KEY + 3))
        }
        val groups = try {
            llmService.findDuplicateAttributes(productClass.name, usage)
        } catch (e: Exception) {
            log.warn("Duplicate spec detection for class '{}' failed: {}", productClass.name, e.message)
            return 0
        }.mapNotNull { keepEstablished(it, established(working, imported)) }

        val defsByName = defs.associateBy { it.name }
        // Grows as aliases are saved: two groups in one pass can name the same alias, and a second insert of it
        // violates the (class_id, alias) unique key — which used to abandon the whole sync for the import.
        val knownAliases = aliasRepo.findByClassId(classId).map { it.alias }.toMutableSet()
        val changed = mutableSetOf<Long>()
        var merged = 0
        groups.forEach { g ->
            val canonicalDef = defsByName[g.canonical] ?: return@forEach
            val aliasDefs = g.aliases.mapNotNull { defsByName[it] }
            if (aliasDefs.isEmpty()) return@forEach
            // The value translations that come with a key merge get the same veto as a spelling merge.
            val valueMap = ValueMergeVeto.filter(g.valueMap).mapKeys { it.key.trim().lowercase() }
            fun translate(v: Any?): Any? = v?.let { valueMap[it.toString().trim().lowercase()] ?: it }

            val conflict = working.values.any { a ->
                val c = a[g.canonical] ?: return@any false
                g.aliases.any { al -> a[al]?.let { !sameValue(translate(it), translate(c)) } ?: false }
            }
            if (conflict) {
                log.info("Not merging {} into {} for class '{}': they differ on the same products", g.aliases, g.canonical, productClass.name)
                return@forEach
            }

            working.forEach { (id, a) ->
                g.aliases.forEach { al ->
                    if (a.containsKey(al)) {
                        val v = a.remove(al)
                        if (a[g.canonical] == null) a[g.canonical] = v
                        changed += id
                    }
                }
                a[g.canonical]?.let { v -> translate(v).let { t -> if (t != v) { a[g.canonical] = t; changed += id } } }
            }
            if (g.valueMap.isNotEmpty()) {
                val all = readStringMap(canonicalDef.valueAliases) + g.valueMap
                attrDefRepo.save(canonicalDef.copy(valueAliases = mapper.writeValueAsString(all)))
            }
            attrDefRepo.deleteAll(aliasDefs)
            g.aliases.filter { knownAliases.add(it) }.forEach {
                aliasRepo.save(AttributeAlias(classId = classId, alias = it, canonicalName = g.canonical))
            }
            merged++
        }
        if (changed.isNotEmpty()) {
            productRepo.saveAll(products.filter { it.id in changed }.map {
                it.copy(attributes = mapper.writeValueAsString(working[it.id]), updatedAt = Instant.now())
            })
        }
        return merged
    }

    /**
     * Rewrites spellings of one value within a text spec ("PSC" -> "Permanent Split Capacitor") to one canonical
     * spelling and records them in the def's valueAliases for [canonicalize]. The LLM proposes the mappings from the
     * spec's values; code keeps only mappings between values the spec actually has, rejects two different numbers
     * and follows chains to a final value. Specs with more than [MAX_SPELLING_VALUES] values (frames, ratios) are
     * codes rather than words and are skipped. Returns the number of values mapped.
     */
    fun mergeValueSpellings(classId: Long, imported: Set<Long>? = null): Int {
        val productClass = productClassRepo.findById(classId).orElse(null) ?: return 0
        val defs = attrDefRepo.findByProductClassId(classId)
            .filter { it.datatype in setOf("text", "enum") && !isIdentifier(it.name) }
        if (defs.isEmpty()) return 0
        val products = productRepo.findByProductClassId(classId)
        val working = products.associate { p -> p.id to readAttributes(p.attributes).toMutableMap() }

        val specs = defs.mapNotNull { d ->
            val counts = working.values.mapNotNull { a -> a[d.name]?.toString()?.trim()?.takeIf { it.isNotEmpty() } }
                .groupingBy { it }.eachCount()
            if (counts.size < 2 || counts.size > MAX_SPELLING_VALUES) null
            else ValueUsage(d.name, counts.entries.sortedByDescending { it.value }.associate { it.key to it.value })
        }
        if (specs.isEmpty()) return 0
        val proposed = try {
            llmService.findValueSynonyms(productClass.name, specs)
        } catch (e: Exception) {
            log.warn("Value spelling detection for class '{}' failed: {}", productClass.name, e.message)
            return 0
        }

        val defsByName = defs.associateBy { it.name }
        val changed = mutableSetOf<Long>()
        var mapped = 0
        val established = established(working, imported)
        proposed.forEach { (key, raw) ->
            val def = defsByName[key] ?: return@forEach
            val map = keepSpellings(resolveSpellings(raw), spellings(established, key))
            if (map.isEmpty()) return@forEach
            val lookup = map.mapKeys { it.key.lowercase() }
            working.forEach { (id, a) ->
                val v = a[key] ?: return@forEach
                lookup[v.toString().trim().lowercase()]?.let { a[key] = it; changed += id }
            }
            attrDefRepo.save(def.copy(valueAliases = mapper.writeValueAsString(readStringMap(def.valueAliases) + map)))
            log.info("Class '{}', spec '{}': merged value spellings {}", productClass.name, key, map)
            mapped += map.size
        }
        if (changed.isNotEmpty()) {
            productRepo.saveAll(products.filter { it.id in changed }.map {
                it.copy(attributes = mapper.writeValueAsString(working[it.id]), updatedAt = Instant.now())
            })
        }
        return mapped
    }

    /** The products an import did not write. */
    private fun established(working: Map<Long, Map<String, Any?>>, imported: Set<Long>?): Collection<Map<String, Any?>> =
        if (imported == null) emptyList() else working.filterKeys { it !in imported }.values

    /** A group turned round so that the name products already use stays, and without other names in use; null when nothing is left to merge. */
    private fun keepEstablished(g: DuplicateGroup, established: Collection<Map<String, Any?>>): DuplicateGroup? {
        val names = listOf(g.canonical) + g.aliases
        val used = names.associateWith { n -> established.count { it[n] != null } }.filterValues { it > 0 }
        if (used.isEmpty()) return g
        val canonical = g.canonical.takeIf { it in used } ?: used.maxByOrNull { it.value }!!.key
        val aliases = names.filter { it !in used }
        return if (aliases.isEmpty()) null else g.copy(canonical = canonical, aliases = aliases, valueMap = keepSpellings(g.valueMap, spellings(established, canonical)))
    }

    private fun spellings(products: Collection<Map<String, Any?>>, name: String): Set<String> = products.mapNotNull { it[name]?.toString()?.trim()?.lowercase() }.toSet()

    /** [map] (variant to spelling) without changing a spelling in [used]: the new one is mapped to it instead. */
    private fun keepSpellings(map: Map<String, String>, used: Set<String>): Map<String, String> {
        val (old, new) = map.entries.partition { it.key.trim().lowercase() in used }
        val turned = old.filter { it.value.trim().lowercase() !in used }.groupBy({ it.value }, { it.key }).mapValues { it.value.first() }
        return new.associate { it.key to (turned[it.value] ?: it.value) } + turned
    }

    /**
     * Applies [AccessorySpecs] to the class's stored products (rows imported before it existed) and removes the
     * definitions of keys no product carries any more. Returns the number of products rewritten.
     */
    fun normalizeAccessorySpecs(classId: Long): Int {
        val products = productRepo.findByProductClassId(classId)
        val current = products.map { p ->
            @Suppress("UNCHECKED_CAST")
            val attrs = readAttributes(p.attributes).filterValues { it != null } as Map<String, Any>
            Triple(p, attrs, AccessorySpecs.normalize(attrs))
        }
        val rewritten = current.filter { (_, attrs, out) -> out != attrs }
        if (rewritten.isNotEmpty()) {
            productRepo.saveAll(rewritten.map { (p, _, out) ->
                p.copy(attributes = mapper.writeValueAsString(out), updatedAt = Instant.now())
            })
        }
        // Also catches defs left behind by an earlier pass.
        val used = current.flatMap { it.third.keys }.toSet()
        val unused = attrDefRepo.findByProductClassId(classId)
            .filter { AccessorySpecs.isSourceKey(it.name) && it.name !in used }
        if (unused.isNotEmpty()) {
            log.info("Removing accessory column defs no product carries: {}", unused.map { it.name })
            attrDefRepo.deleteAll(unused)
        }
        return rewritten.size
    }

    /** Follows variant -> canonical chains to a value that is not itself a variant; drops cycles and number clashes. */
    private fun resolveSpellings(raw: Map<String, String>): Map<String, String> =
        raw.mapNotNull { (variant, first) ->
            var target = first
            val seen = mutableSetOf(variant)
            while (target in raw) {
                if (!seen.add(target)) return@mapNotNull null
                target = raw.getValue(target)
            }
            val nv = SpecNumbers.parse(variant)
            val nt = SpecNumbers.parse(target)
            when {
                nv != null && nt != null && abs(nv - nt) >= 1e-9 -> null
                variant.equals(target, ignoreCase = true) -> null
                // One value says more than the other, whatever the model claims they mean.
                !ValueMergeVeto.allows(variant, target) -> {
                    log.info("Not merging value '{}' into '{}': one says more than the other", variant, target)
                    null
                }
                else -> variant to target
            }
        }.toMap()

    /** Names the class's specs were once extracted under, which [canonicalize] translates. */
    fun otherNames(classId: Long): Set<String> = aliasRepo?.findByClassId(classId).orEmpty().map { it.alias }.toSet()

    /** Translates alias keys and value spellings to the class's canonical form (new products and tender lines). */
    fun canonicalize(classId: Long, attributes: Map<String, Any>): Map<String, Any> {
        val split = AccessorySpecs.normalize(attributes)
        val aliases = aliasRepo?.findByClassId(classId)?.associate { it.alias to it.canonicalName }.orEmpty()
        val valueMaps = attrDefRepo.findByProductClassId(classId)
            .filter { it.valueAliases.isNotBlank() && it.valueAliases != "{}" }
            .associate { d -> d.name to readStringMap(d.valueAliases).mapKeys { it.key.trim().lowercase() } }
        if (aliases.isEmpty() && valueMaps.isEmpty()) return split
        val out = LinkedHashMap<String, Any>()
        split.forEach { (k, v) ->
            val key = aliases[k] ?: k
            if (key == k || !out.containsKey(key)) out[key] = v
        }
        valueMaps.forEach { (k, m) -> out[k]?.let { v -> m[v.toString().trim().lowercase()]?.let { out[k] = it } } }
        return out
    }

    private fun sameValue(a: Any?, b: Any?): Boolean {
        if (a == null || b == null) return a == b
        val na = SpecNumbers.parse(a)
        val nb = SpecNumbers.parse(b)
        if (na != null && nb != null) return abs(na - nb) < 1e-9
        return a.toString().trim().equals(b.toString().trim(), ignoreCase = true)
    }

    private fun readAttributes(json: String): Map<String, Any?> =
        runCatching { mapper.readValue<Map<String, Any?>>(json) }.getOrDefault(emptyMap())

    private fun readStringMap(json: String): Map<String, String> =
        runCatching { mapper.readValue<Map<String, String>>(json) }.getOrDefault(emptyMap())

    fun syncClass(classId: Long, imported: Set<Long>? = null): SyncResult {
        val productClass = productClassRepo.findById(classId).orElse(null) ?: return SyncResult()
        val products = productRepo.findByProductClassId(classId)
        val values = mutableMapOf<String, MutableList<Any>>()
        val before = mutableMapOf<String, MutableList<Any>>()
        products.forEach { p ->
            val attrs: Map<String, Any?> = runCatching { mapper.readValue<Map<String, Any?>>(p.attributes) }.getOrDefault(emptyMap())
            attrs.forEach { (k, v) -> if (v != null && v.toString().isNotBlank()) {
                values.getOrPut(k) { mutableListOf() }.add(v)
                if (imported != null && p.id !in imported) before.getOrPut(k) { mutableListOf() }.add(v)
            } }
        }
        val minCount = max(1, ceil(products.size * MIN_SHARE).toInt())
        val defs = attrDefRepo.findByProductClassId(classId)

        val identifierDefs = defs.filter { isIdentifier(it.name) }
        if (identifierDefs.isNotEmpty()) attrDefRepo.deleteAll(identifierDefs)

        var fixed = 0
        defs.filterNot { isIdentifier(it.name) }.forEach { def ->
            // How a property is compared is settled by the products that had it first.
            val seen = before[def.name] ?: values[def.name]
            // Without product data the datatype can't be checked, but a numeric unit still follows the key suffix.
            val datatype = seen?.let { inferDatatype(it, def.datatype) } ?: def.datatype
            val unit = if (datatype == "numeric") unitFromKey(def.name) ?: def.canonicalUnit else null
            val matchOp = matchOpFor(datatype, def.matchOp, def.name)
            if (datatype != def.datatype || unit != def.canonicalUnit || matchOp != def.matchOp) {
                attrDefRepo.save(def.copy(datatype = datatype, canonicalUnit = unit, matchOp = matchOp))
                fixed++
            }
        }

        val defined = defs.map { it.name }.toSet()
        val missing = values.filter { (k, v) -> k !in defined && !isIdentifier(k) && v.size >= minCount }
        if (missing.isNotEmpty()) {
            val meta: Map<String, AttributeMeta> = try {
                llmService.defineAttributes(productClass.name, missing.map { (k, v) ->
                    AttributeSample(k, v.map { it.toString() }.distinct().take(SAMPLES_PER_KEY))
                }).associateBy { it.name }
            } catch (e: Exception) {
                log.warn("Attribute labels/match rules for class '{}' fell back to defaults: {}", productClass.name, e.message)
                emptyMap()
            }
            missing.forEach { (key, seen) ->
                val datatype = inferDatatype(seen, current = null)
                attrDefRepo.save(AttributeDef(
                    productClass = productClass,
                    name = key,
                    label = meta[key]?.label ?: humanize(key),
                    datatype = datatype,
                    matchOp = matchOpFor(datatype, meta[key]?.matchOp ?: "eq", key),
                    canonicalUnit = if (datatype == "numeric") unitFromKey(key) else null
                ))
            }
        }
        return SyncResult(added = missing.size, fixed = fixed, removed = identifierDefs.size)
    }

    private fun isIdentifier(key: String) =
        key in IDENTIFIER_KEYS || key.endsWith("_item_no") || key.endsWith("_mpn")

    /** numeric when nearly all values are numbers; bool when all are booleans; enum kept if it was enum; else text. */
    private fun inferDatatype(seen: List<Any>, current: String?): String {
        if (seen.all { it is Boolean || it.toString().lowercase() in setOf("true", "false") }) return "bool"
        val numeric = seen.count { SpecNumbers.parse(it) != null }
        if (numeric >= seen.size * NUMERIC_SHARE) return "numeric"
        return if (current == "enum") "enum" else "text"
    }

    /**
     * gte/lte compare numbers, so any other datatype would be UNVERIFIABLE under them and has to use eq — except
     * the lettered scales in [OrderedSpecScales], where a higher value satisfies a lower request (insulation
     * class H answers a request for F). Those get gte, since being asked for F and offering H is not a deviation.
     */
    private fun matchOpFor(datatype: String, requested: String, name: String = ""): String = when {
        OrderedSpecScales.isOrdered(name) -> if (requested == "lte") "lte" else "gte"
        datatype == "numeric" && requested in setOf("eq", "gte", "lte") -> requested
        else -> "eq"
    }

    private fun unitFromKey(key: String): String? =
        UNIT_SUFFIXES.entries.firstOrNull { key.endsWith("_${it.key}") }?.value

    private fun humanize(key: String) =
        key.split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }

    internal companion object {
        const val MIN_SHARE = 0.05
        const val NUMERIC_SHARE = 0.9
        const val SAMPLES_PER_KEY = 5
        const val MAX_MERGE_PASSES = 3
        const val MAX_SPELLING_VALUES = 40
        val IDENTIFIER_KEYS = setOf("item_no", "mpn", "manualLink", "description", "sku")
        /** Key suffix -> canonical unit, using the unit_conversion table's symbols where it has them. */
        val UNIT_SUFFIXES = linkedMapOf(
            "pct" to "%", "rpm" to "rpm", "hp" to "hp", "kw" to "kW", "w" to "W", "kv" to "kV", "v" to "V",
            "ma" to "mA", "a" to "A", "khz" to "kHz", "hz" to "Hz", "c" to "°C", "f" to "°F", "mm" to "mm",
            "cm" to "cm", "m" to "m", "in" to "in", "ft" to "ft", "kg" to "kg", "lb" to "lb", "oz" to "oz",
            "mfd" to "µF", "uf" to "µF", "psi" to "psi", "db" to "dB", "cfm" to "cfm", "gpm" to "gpm"
        )
    }
}
