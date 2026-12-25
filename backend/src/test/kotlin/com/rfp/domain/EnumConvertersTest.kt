package com.rfp.domain

import jakarta.persistence.Convert
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * The CHECK constraints of V17-V19 accept lower-case names only. These read the constraint out of the migration
 * itself, so adding a constant without its migration fails here rather than on the first insert in production.
 */
class EnumConvertersTest {

    private fun allowed(migration: String, column: String): Set<String> {
        val sql = javaClass.getResource("/db/migration/$migration")!!.readText()
        val list = Regex("""CHECK \($column IN\s*\(([^)]*)\)""").find(sql)!!.groupValues[1]
        return Regex("'([^']+)'").findAll(list).map { it.groupValues[1] }.toSet()
    }

    @Test
    fun `every constant is written as a value its CHECK constraint accepts`() {
        val provenance = ProvenanceConverter()
        val change = DiffChangeConverter()
        val resolution = DiffResolutionConverter()
        val kind = DocumentKindConverter()

        assertThat(Provenance.entries.map { provenance.convertToDatabaseColumn(it) })
            .containsExactlyInAnyOrderElementsOf(allowed("V17__product_attribute.sql", "provenance"))
        assertThat(CatalogDiff.Change.entries.map { change.convertToDatabaseColumn(it) })
            .containsExactlyInAnyOrderElementsOf(allowed("V18__catalog_diff.sql", "change"))
        assertThat(CatalogDiff.Resolution.entries.map { resolution.convertToDatabaseColumn(it) })
            .containsExactlyInAnyOrderElementsOf(allowed("V18__catalog_diff.sql", "resolution"))
        val alias = ClassAliasSourceConverter()
        assertThat(ClassAlias.Source.entries.map { alias.convertToDatabaseColumn(it) })
            .containsExactlyInAnyOrderElementsOf(allowed("V20__class_embedding.sql", "source"))
        assertThat(Document.Kind.entries.map { kind.convertToDatabaseColumn(it) })
            .containsExactlyInAnyOrderElementsOf(allowed("V35__document_templates.sql", "kind"))
    }

    @Test
    fun `what was written reads back as the same constant`() {
        val converter = ProvenanceConverter()
        Provenance.entries.forEach {
            assertThat(converter.convertToEntityAttribute(converter.convertToDatabaseColumn(it))).isEqualTo(it)
        }
    }

    @Test
    fun `the entities use the converters`() {
        fun converted(type: Class<*>, field: String) = type.getDeclaredField(field).isAnnotationPresent(Convert::class.java)
        assertThat(converted(ProductAttribute::class.java, "provenance")).isTrue()
        assertThat(converted(CatalogDiff::class.java, "change")).isTrue()
        assertThat(converted(CatalogDiff::class.java, "resolution")).isTrue()
        assertThat(converted(Document::class.java, "kind")).isTrue()
    }
}
