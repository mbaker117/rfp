package com.rfp.domain

import jakarta.persistence.AttributeConverter
import jakarta.persistence.Converter

/**
 * Stores an enum as its lower-case name, which is what the CHECK constraints of V17-V19 accept
 * (`'llm_parse'`, `'field_changed'`, `'price_list'`).
 *
 * `@Enumerated(EnumType.STRING)` writes the constant's own name, `LLM_PARSE`, and Postgres refuses the row. No unit
 * test can see that, and `ddl-auto: validate` compares types rather than constraints, so the tables looked correct
 * for as long as nothing wrote to them.
 */
abstract class LowerCaseEnumConverter<E : Enum<E>>(private val type: Class<E>) : AttributeConverter<E, String> {
    override fun convertToDatabaseColumn(attribute: E?): String? = attribute?.name?.lowercase()

    override fun convertToEntityAttribute(dbData: String?): E? =
        dbData?.let { java.lang.Enum.valueOf(type, it.uppercase()) }
}

@Converter
class ProvenanceConverter : LowerCaseEnumConverter<Provenance>(Provenance::class.java)

@Converter
class DiffChangeConverter : LowerCaseEnumConverter<CatalogDiff.Change>(CatalogDiff.Change::class.java)

@Converter
class DiffResolutionConverter : LowerCaseEnumConverter<CatalogDiff.Resolution>(CatalogDiff.Resolution::class.java)

@Converter
class DocumentKindConverter : LowerCaseEnumConverter<Document.Kind>(Document.Kind::class.java)

@Converter
class ClassAliasSourceConverter : LowerCaseEnumConverter<ClassAlias.Source>(ClassAlias.Source::class.java)
