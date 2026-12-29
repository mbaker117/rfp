package com.rfp.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.rfp.domain.*
import com.rfp.dto.*
import com.rfp.repository.*
import com.rfp.service.matching.SafetyCritical
import io.mockk.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Optional
import java.util.concurrent.atomic.AtomicLong

/** Merging spec keys that mean the same thing ("phase" / "phases") into one canonical key per class. */
class AttributeMergeTest {

    private val productClassRepo = mockk<ProductClassRepository>()
    private val attrDefRepo = mockk<AttributeDefRepository>()
    private val productRepo = mockk<ProductRepository>()
    private val aliasRepo = mockk<AttributeAliasRepository>()
    private val llmService = mockk<LlmService>()
    private val mapper = ObjectMapper().apply { findAndRegisterModules() }

    private val supplier = Supplier(id = 1L, name = "Grainger")
    private val motors = ProductClass(id = 10L, name = "AC Motor")
    private val defs = mutableListOf<AttributeDef>()
    private val products = mutableListOf<Product>()
    private val aliases = mutableListOf<AttributeAlias>()
    private val ids = AtomicLong(500)

    private fun service() = AttributeSchemaService(productClassRepo, attrDefRepo, productRepo, llmService, aliasRepo)
    private fun product(attrs: String) =
        Product(id = ids.incrementAndGet(), supplier = supplier, productClass = motors, name = "Motor", attributes = attrs, source = "upload")
    private fun def(name: String, datatype: String = "text") =
        AttributeDef(id = ids.incrementAndGet(), productClass = motors, name = name, label = name, datatype = datatype, matchOp = "eq")
    private fun attrsOf(p: Product): Map<String, Any?> = mapper.readValue(p.attributes)

    @BeforeEach
    fun setUp() {
        every { productClassRepo.findById(10L) } returns Optional.of(motors)
        every { productRepo.findByProductClassId(10L) } answers { products.toList() }
        every { productRepo.saveAll(any<Iterable<Product>>()) } answers {
            val saved = firstArg<Iterable<Product>>().toList()
            saved.forEach { s -> products.replaceAll { if (it.id == s.id) s else it } }
            saved
        }
        every { attrDefRepo.findByProductClassId(10L) } answers { defs.toList() }
        every { attrDefRepo.save(any()) } answers {
            val d = firstArg<AttributeDef>()
            val saved = if (d.id == 0L) d.copy(id = ids.incrementAndGet()) else d
            defs.removeIf { it.id == saved.id }; defs.add(saved); saved
        }
        every { attrDefRepo.deleteAll(any<Iterable<AttributeDef>>()) } answers {
            val gone = firstArg<Iterable<AttributeDef>>().map { it.id }.toSet(); defs.removeIf { it.id in gone }
        }
        every { aliasRepo.findByClassId(10L) } answers { aliases.toList() }
        every { aliasRepo.save(any()) } answers { firstArg<AttributeAlias>().also { aliases.add(it) } }
    }

    @Test
    fun `alias values move to the canonical key, values are translated and the alias def is removed`() {
        repeat(3) { products += product("""{"phase":"Single","power_hp":1}""") }
        repeat(2) { products += product("""{"phases":3,"power_hp":2}""") }
        defs += def("phase"); defs += def("phases", "numeric"); defs += def("power_hp", "numeric")
        every { llmService.findDuplicateAttributes("AC Motor", any()) } returns
            listOf(DuplicateGroup("phase", listOf("phases"), mapOf("Single" to "1", "Three" to "3")))

        val merged = service().mergeDuplicates(10L)

        assertThat(merged).isEqualTo(1)
        assertThat(products.map { attrsOf(it)["phase"].toString() }).containsExactly("1", "1", "1", "3", "3")
        assertThat(products).noneMatch { attrsOf(it).containsKey("phases") }
        assertThat(defs.map { it.name }).containsExactlyInAnyOrder("phase", "power_hp")
        assertThat(defs.single { it.name == "phase" }.valueAliases).contains("\"Single\":\"1\"")
        assertThat(aliases.map { it.alias to it.canonicalName }).containsExactly("phases" to "phase")
    }

    @Test
    fun `keys that disagree on the same products are different specs and are not merged`() {
        repeat(5) { products += product("""{"shaft_dia_in":0.625,"body_dia_in":5.5}""") }
        defs += def("shaft_dia_in", "numeric"); defs += def("body_dia_in", "numeric")
        every { llmService.findDuplicateAttributes(any(), any()) } returns listOf(DuplicateGroup("shaft_dia_in", listOf("body_dia_in")))

        val merged = service().mergeDuplicates(10L)

        assertThat(merged).isEqualTo(0)
        assertThat(products).allMatch { attrsOf(it).containsKey("body_dia_in") }
        assertThat(defs).hasSize(2)
        assertThat(aliases).isEmpty()
    }

    @Test
    fun `when both keys are on a product with the same value the canonical one is kept`() {
        products += product("""{"frame":"143TC","frame_designation":"143TC"}""")
        products += product("""{"frame_designation":"56C"}""")
        defs += def("frame"); defs += def("frame_designation")
        every { llmService.findDuplicateAttributes(any(), any()) } returns listOf(DuplicateGroup("frame", listOf("frame_designation")))

        service().mergeDuplicates(10L)

        assertThat(products.map { attrsOf(it) }).containsExactly(mapOf("frame" to "143TC"), mapOf("frame" to "56C"))
    }

    @Test
    fun `canonicalize translates alias keys and values for new products and tender lines`() {
        aliases += AttributeAlias(classId = 10L, alias = "phases", canonicalName = "phase")
        defs += def("phase").copy(valueAliases = """{"single":"1","three":"3"}""")

        val out = service().canonicalize(10L, mapOf("phases" to "Three", "power_hp" to 1.0))

        assertThat(out).isEqualTo(mapOf("phase" to "3", "power_hp" to 1.0))
    }

    @Test
    fun `merge is skipped without an llm call when a class has fewer than two spec keys`() {
        products += product("""{"power_hp":1}""")
        defs += def("power_hp", "numeric")

        assertThat(service().mergeDuplicates(10L)).isEqualTo(0)
        verify(exactly = 0) { llmService.findDuplicateAttributes(any(), any()) }
    }

    @Test
    fun `groups naming unknown keys are ignored`() {
        products += product("""{"phase":"1","phases":1}""")
        defs += def("phase"); defs += def("phases")
        every { llmService.findDuplicateAttributes(any(), any()) } returns listOf(DuplicateGroup("phase", listOf("invented")))

        assertThat(service().mergeDuplicates(10L)).isEqualTo(0)
        assertThat(defs).hasSize(2)
    }

    @Test
    fun `value spellings are rewritten to the canonical spelling and recorded for canonicalize`() {
        repeat(4) { products += product("""{"motor_type":"Permanent Split Capacitor"}""") }
        products += product("""{"motor_type":"PSC"}""")
        products += product("""{"motor_type":"3-Phase"}""")
        products += product("""{"motor_type":"Three-Phase"}""")
        defs += def("motor_type")
        every { llmService.findValueSynonyms("AC Motor", any()) } returns
            mapOf("motor_type" to mapOf("PSC" to "Permanent Split Capacitor", "3-Phase" to "Three-Phase"))

        assertThat(service().mergeValueSpellings(10L)).isEqualTo(2)

        assertThat(products.map { attrsOf(it)["motor_type"] }.distinct())
            .containsExactlyInAnyOrder("Permanent Split Capacitor", "Three-Phase")
        assertThat(service().canonicalize(10L, mapOf("motor_type" to "psc")))
            .isEqualTo(mapOf("motor_type" to "Permanent Split Capacitor"))
    }

    @Test
    fun `value spellings sends counts, follows chains and rejects different numbers`() {
        products += product("""{"enclosure":"TEFC","voltage":"115"}""")
        products += product("""{"enclosure":"Totally Enclosed Fan Cooled","voltage":"230"}""")
        products += product("""{"enclosure":"Tot. Encl. Fan Cooled","voltage":"115"}""")
        defs += def("enclosure"); defs += def("voltage"); defs += def("power_hp", "numeric")
        val sent = slot<List<ValueUsage>>()
        every { llmService.findValueSynonyms(any(), capture(sent)) } returns mapOf(
            "enclosure" to mapOf("Tot. Encl. Fan Cooled" to "TEFC", "TEFC" to "Totally Enclosed Fan Cooled"),
            "voltage" to mapOf("115" to "230")
        )

        assertThat(service().mergeValueSpellings(10L)).isEqualTo(2)

        assertThat(sent.captured.map { it.name }).containsExactlyInAnyOrder("enclosure", "voltage")
        assertThat(sent.captured.single { it.name == "voltage" }.values).isEqualTo(mapOf("115" to 2, "230" to 1))
        assertThat(products.map { attrsOf(it)["enclosure"] }.distinct()).containsExactly("Totally Enclosed Fan Cooled")
        assertThat(products.map { attrsOf(it)["voltage"] }).containsExactly("115", "230", "115")
    }

    @Test
    fun `a proposed value merge that claims more than the catalog said is refused`() {
        // The real proposal that turned 77 one-way gearmotors into reversible ones.
        repeat(3) { products += product("""{"rotation":"CW"}""") }
        repeat(2) { products += product("""{"rotation":"CW/CCW"}""") }
        products += product("""{"rotation":"CCW"}""")
        defs += def("rotation")
        every { llmService.findValueSynonyms(any(), any()) } returns
            mapOf("rotation" to mapOf("CW" to "CW/CCW", "CCW" to "CW/CCW"))

        assertThat(service().mergeValueSpellings(10L)).isEqualTo(0)

        assertThat(products.map { attrsOf(it)["rotation"] })
            .containsExactly("CW", "CW", "CW", "CW/CCW", "CW/CCW", "CCW")
        assertThat(defs.single().valueAliases).isIn("{}", "")
    }

    @Test
    fun `the same alias named by two groups is saved once, not twice`() {
        // Saving it twice violates the (class_id, alias) unique key, which used to abandon the whole sync.
        products += product("""{"pitch":1.0,"pitch_length":1.0,"length":2.0}""")
        defs += def("pitch", "numeric"); defs += def("pitch_length", "numeric"); defs += def("length", "numeric")
        every { llmService.findDuplicateAttributes(any(), any()) } returns listOf(
            DuplicateGroup("pitch", listOf("pitch_length")),
            DuplicateGroup("length", listOf("pitch_length"))
        )

        service().mergeDuplicates(10L)

        assertThat(aliases).hasSize(1)
        assertThat(aliases.single().alias).isEqualTo("pitch_length")
    }

    @Test
    fun `a class that fails does not stop the others from being synced`() {
        val other = ProductClass(id = 11L, name = "AC Gearmotor")
        every { productClassRepo.findById(11L) } returns Optional.of(other)
        every { productRepo.findByProductClassId(11L) } throws IllegalStateException("database hiccup")
        repeat(3) { products += product("""{"power_hp":1}""") }
        every { llmService.defineAttributes(any(), any()) } answers {
            secondArg<List<AttributeSample>>().map { AttributeMeta(it.name, it.name, "eq") }
        }
        every { llmService.findDuplicateAttributes(any(), any()) } returns emptyList()
        every { llmService.findValueSynonyms(any(), any()) } returns emptyMap()

        val result = service().syncClasses(listOf(11L, 10L))

        assertThat(result.added).isEqualTo(1)                       // class 10 was still synced
        assertThat(defs.map { it.name }).contains("power_hp")
    }

    @Test
    fun `value spellings are not checked for specs with a single value or no text specs`() {
        repeat(3) { products += product("""{"enclosure":"TEFC","power_hp":1}""") }
        defs += def("enclosure"); defs += def("power_hp", "numeric")

        assertThat(service().mergeValueSpellings(10L)).isEqualTo(0)
        verify(exactly = 0) { llmService.findValueSynonyms(any(), any()) }
    }

    @Test
    fun `accessory columns on stored products are split and the old def is removed`() {
        products += product("""{"capacitor_req":"Included","power_hp":1}""")
        products += product("""{"capacitor_req":"2MDV6","power_hp":2}""")
        products += product("""{"power_hp":3}""")
        defs += def("capacitor_req"); defs += def("power_hp", "numeric")

        assertThat(service().normalizeAccessorySpecs(10L)).isEqualTo(2)

        assertThat(products.map { attrsOf(it) }).containsExactly(
            mapOf("capacitor_included" to true, "power_hp" to 1),
            mapOf("capacitor_item_no" to "2MDV6", "capacitor_included" to false, "power_hp" to 2),
            mapOf("power_hp" to 3)
        )
        assertThat(defs.map { it.name }).containsExactly("power_hp")

        // A def left behind by an earlier pass is removed even when no product needs rewriting.
        defs += def("capacitor_required")
        assertThat(service().normalizeAccessorySpecs(10L)).isEqualTo(0)
        assertThat(defs.map { it.name }).containsExactly("power_hp")
    }

    @Test
    fun `merging repeats until a pass finds nothing new`() {
        products += product("""{"phase":"1","motor_type":"PSC","power_hp":1}""")
        products += product("""{"phases":3,"motor_subtype":"Split-Phase","power_hp":2}""")
        defs += def("phase"); defs += def("phases"); defs += def("motor_type"); defs += def("motor_subtype"); defs += def("power_hp", "numeric")
        every { llmService.findDuplicateAttributes(any(), any()) } returnsMany listOf(
            listOf(DuplicateGroup("phase", listOf("phases"))),
            listOf(DuplicateGroup("motor_type", listOf("motor_subtype"))),
            emptyList()
        )

        assertThat(service().mergeUntilStable(10L)).isEqualTo(2)
        verify(exactly = 3) { llmService.findDuplicateAttributes(any(), any()) }
        assertThat(defs.map { it.name }).containsExactlyInAnyOrder("phase", "motor_type", "power_hp")
    }

    @Test
    fun `an import takes over the names and spellings the catalog has, whichever the model prefers`() {
        repeat(3) { products += product("""{"insulation_class":"F","enclosure":"TEFC","rating_v":230}""") }
        val old = products.toList()
        repeat(5) { products += product("""{"thermal_class":"H","enclosure":"Totally Enclosed","rating_v":"230/400"}""") }
        val imported = products.drop(3).map { it.id }.toSet()
        defs += def("insulation_class"); defs += def("enclosure"); defs += def("rating_v", "numeric")
        every { llmService.defineAttributes(any(), any()) } returns emptyList()
        every { llmService.findDuplicateAttributes(any(), any()) } returns listOf(DuplicateGroup("thermal_class", listOf("insulation_class")))
        every { llmService.findValueSynonyms(any(), any()) } returns mapOf("enclosure" to mapOf("TEFC" to "T.E.F.C."), "insulation_class" to emptyMap())
        products += product("""{"enclosure":"T.E.F.C."}""")

        service().syncClasses(listOf(10L), imported = imported + products.last().id)

        assertThat(products.take(3)).isEqualTo(old)
        assertThat(products.drop(3).take(5)).allMatch { attrsOf(it)["insulation_class"] == "H" && !attrsOf(it).containsKey("thermal_class") }
        assertThat(attrsOf(products.last())["enclosure"]).isEqualTo("TEFC")
        assertThat(aliases.map { it.alias to it.canonicalName }).containsExactly("thermal_class" to "insulation_class")
        // The new supplier's dual ratings are no reason to compare everybody's voltage as words.
        assertThat(defs.single { it.name == "rating_v" }.datatype).isEqualTo("numeric")
    }

    @Test
    fun `an import does not merge two names that are both in use`() {
        products += product("""{"phase":3}"""); products += product("""{"phases":3}""")
        val new = product("""{"phase":1}""").also { products += it }
        defs += def("phase", "numeric"); defs += def("phases", "numeric")
        every { llmService.findDuplicateAttributes(any(), any()) } returns listOf(DuplicateGroup("phase", listOf("phases")))

        assertThat(service().mergeDuplicates(10L, setOf(new.id))).isEqualTo(0)
        assertThat(service().mergeDuplicates(10L)).isEqualTo(1)
    }

    @Test
    fun `names that say the same are merged without a model, also when they are rare, and the voltage is kept`() {
        repeat(40) { products += product("""{"breaking_capacity_icu_ka":36,"breaking_capacity_ics_ka":18,"breaking_capacity_voltage_v":415}""") }
        products += product("""{"icu_ka":50,"breaking_capacity_415v_ka":50}""")
        products += product("""{"breaking_capacity_415v_kA":70}""")
        products += product("""{"interrupting_capacity_ka":25,"current_rating_a":16}""")
        products += product("""{"rated_current_a":32}""")
        defs += def("breaking_capacity_icu_ka", "numeric"); defs += def("breaking_capacity_ics_ka", "numeric"); defs += def("icu_ka", "numeric")

        assertThat(service().mergeSameNames(10L)).isGreaterThanOrEqualTo(2)

        assertThat(attrsOf(products[0])).isEqualTo(mapOf("breaking_capacity_icu_ka" to 36, "breaking_capacity_ics_ka" to 18, "breaking_capacity_voltage_v" to 415))
        assertThat(products.drop(40).map { attrsOf(it) }).containsExactly(
            mapOf("breaking_capacity_icu_ka" to 50, "breaking_capacity_voltage_v" to 415),
            mapOf("breaking_capacity_icu_ka" to 70, "breaking_capacity_voltage_v" to 415),
            mapOf("breaking_capacity_icu_ka" to 25, "current_rating_a" to 16).mapKeys { if (it.key == "current_rating_a" && aliases.any { a -> a.alias == "current_rating_a" }) "rated_current_a" else it.key },
            mapOf("rated_current_a" to 32).mapKeys { if (aliases.any { a -> a.alias == "rated_current_a" }) "current_rating_a" else it.key })
        assertThat(defs.map { it.name }).containsExactlyInAnyOrder("breaking_capacity_icu_ka", "breaking_capacity_ics_ka")
        assertThat(aliases.filter { it.canonicalName == "breaking_capacity_icu_ka" }.map { it.alias })
            .containsExactlyInAnyOrder("icu_ka", "breaking_capacity_415v_ka", "breaking_capacity_415v_kA", "interrupting_capacity_ka")
        // A later catalog, or a tender, that says it the other way.
        assertThat(service().canonicalize(10L, mapOf("breaking_capacity_415v_ka" to 36))).isEqualTo(mapOf("breaking_capacity_icu_ka" to 36, "breaking_capacity_voltage_v" to 415))
        assertThat(service().canonicalize(10L, mapOf("icu_ka" to 36))).isEqualTo(mapOf("breaking_capacity_icu_ka" to 36))
        assertThat(service().mergeSameNames(10L)).isEqualTo(0)
    }

    @Test
    fun `a class that tells two breaking capacities apart keeps its plain names`() {
        repeat(3) { products += product("""{"rated_short_circuit_capacity_ka":10,"rated_ultimate_short_circuit_breaking_capacity_ka":15}""") }
        products += product("""{"breaking_capacity_ka":16}"""); products += product("""{"icu_ka":25}""")

        assertThat(service().mergeSameNames(10L)).isEqualTo(1)

        assertThat(attrsOf(products[3])).containsKey("breaking_capacity_ka")
        assertThat(attrsOf(products[4])).isEqualTo(mapOf("rated_ultimate_short_circuit_breaking_capacity_ka" to 25))
    }

    @Test
    fun `ratings at two voltages stay two properties, also when a model would join them`() {
        products += product("""{"interrupting_rating_240v_ka":65}"""); products += product("""{"interrupting_rating_480v_ka":25}"""); products += product("""{"icu_ka":36}""")
        defs += def("interrupting_rating_240v_ka", "numeric"); defs += def("interrupting_rating_480v_ka", "numeric")
        every { llmService.findDuplicateAttributes(any(), any()) } returns listOf(DuplicateGroup("interrupting_rating_240v_ka", listOf("interrupting_rating_480v_ka")))

        assertThat(service().mergeSameNames(10L)).isEqualTo(0)
        assertThat(service().mergeDuplicates(10L)).isEqualTo(0)
    }

    @Test
    fun `an import takes over the catalog's name although its own is more common, and earlier translations follow`() {
        products += product("""{"interrupting_rating_ka":36}""")
        val new = List(5) { product("""{"icu_ka":50}""") }.also { products += it }
        defs += def("interrupting_rating_ka", "numeric")
        aliases += AttributeAlias(id = 1, classId = 10L, alias = "kaic", canonicalName = "icu_ka")
        every { aliasRepo.save(any()) } answers { firstArg<AttributeAlias>().also { n -> aliases.removeIf { it.alias == n.alias }; aliases.add(n) } }

        assertThat(service().mergeSameNames(10L, new.map { it.id }.toSet())).isEqualTo(1)

        assertThat(products).allMatch { attrsOf(it).containsKey("interrupting_rating_ka") }
        assertThat(aliases.associate { it.alias to it.canonicalName }).isEqualTo(mapOf("kaic" to "interrupting_rating_ka", "icu_ka" to "interrupting_rating_ka"))
    }

    @Test
    fun `a safety requirement stays one under every name it is merged into`() {
        listOf("icu_ka", "interrupting_capacity_ka", "ics_ka", "rupturing_capacity_ka", "breaking_capacity_ka").forEach { assertThat(SafetyCritical.byName(it)).describedAs(it).isTrue() }
        assertThat(SafetyCritical.byName("rated_current_a")).isFalse()

        repeat(3) { products += product("""{"rated_current_a":16}""") }; products += product("""{"current_rating_a":16}""")
        defs += def("rated_current_a", "numeric").copy(requiredForCompliance = false)
        defs += def("current_rating_a", "numeric").copy(safetyCritical = true, required = true)
        assertThat(service().mergeSameNames(10L)).isEqualTo(1)
        assertThat(defs.single().let { listOf(it.name, it.safetyCritical, it.required, it.requiredForCompliance) }).isEqualTo(listOf("rated_current_a", true, true, true))
    }

    @Test
    fun `what a name alone made a safety matter stays one, unless a person said it is not`() {
        products += product("""{"rating":600}"""); products += product("""{"voltage_v":600}""")
        defs += def("rating", "numeric"); defs += def("voltage_v", "numeric")
        every { llmService.findDuplicateAttributes(any(), any()) } returns listOf(DuplicateGroup("rating", listOf("voltage_v")))
        val before = defs.toList(); val stored = products.toList()
        assertThat(service().mergeDuplicates(10L)).isEqualTo(1)
        assertThat(defs.single().safetyCritical).isTrue()

        defs.clear(); defs += before.map { if (it.name == "rating") it.copy(safetyCritical = false) else it }; aliases.clear(); products.clear(); products += stored
        assertThat(service().mergeDuplicates(10L)).isEqualTo(1)
        assertThat(defs.single().safetyCritical).isFalse()
    }

    @Test
    fun `two voltages never end up under one name, in one step or in two`() {
        products += product("""{"icu_ka":36}"""); products += product("""{"interrupting_rating_240v_ka":65}"""); products += product("""{"interrupting_rating_480v_ka":25}""")
        listOf("icu_ka", "interrupting_rating_240v_ka", "interrupting_rating_480v_ka").forEach { defs += def(it, "numeric") }
        every { llmService.findDuplicateAttributes(any(), any()) } returns listOf(DuplicateGroup("icu_ka", listOf("interrupting_rating_240v_ka", "interrupting_rating_480v_ka")))
        assertThat(service().mergeDuplicates(10L)).isEqualTo(0)

        aliases += AttributeAlias(classId = 10L, alias = "interrupting_rating_240v_ka", canonicalName = "icu_ka")
        every { llmService.findDuplicateAttributes(any(), any()) } returns listOf(DuplicateGroup("icu_ka", listOf("interrupting_rating_480v_ka")))
        assertThat(service().mergeDuplicates(10L)).isEqualTo(0)

        // Translations from before this was refused: a line that asks for both keeps both.
        aliases += AttributeAlias(classId = 10L, alias = "interrupting_rating_480v_ka", canonicalName = "icu_ka")
        val asked = mapOf<String, Any>("interrupting_rating_240v_ka" to 65, "interrupting_rating_480v_ka" to 25)
        assertThat(service().canonicalize(10L, asked)).isEqualTo(asked)
    }
}
