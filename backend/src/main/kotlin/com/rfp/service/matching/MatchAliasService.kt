package com.rfp.service.matching

import com.rfp.domain.MatchAlias
import com.rfp.repository.MatchAliasRepository
import com.rfp.service.AuditLog
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * Phrases people taught the matcher (§6.8): "the usual board breaker" is this product, "power switch" is that class.
 *
 * One phrase means one thing. A second meaning is kept as a conflict for an admin to settle, and never replaces the
 * first by itself. What an ordinary user proposes waits for an admin too, because it would apply to everybody.
 */
@Service
open class MatchAliasService(private val repo: MatchAliasRepository, private val audit: AuditLog) {

    /** The active phrases, read once per run. */
    open fun active(): KnownPhrases = KnownPhrases(repo.findByStatus(ACTIVE))

    open fun list(): List<MatchAlias> = repo.findAll().sortedWith(compareBy({ ORDER.indexOf(it.status) }, { it.alias }, { it.id }))

    @Transactional
    open fun propose(text: String, productId: Long?, classId: Long?, actor: Long, admin: Boolean, source: String = "correction"): MatchAlias {
        val alias = checked(text)
        val same = repo.findByAlias(alias)
        same.firstOrNull { it.productId == productId && it.classId == classId && it.status != "off" }?.let { known ->
            return if (admin && known.status == "pending") setStatus(known.id, ACTIVE, actor) else known
        }
        val status = when {
            same.any { it.status == ACTIVE } -> "conflict"
            admin -> ACTIVE
            else -> "pending"
        }
        val saved = repo.saveAndFlush(MatchAlias(alias = alias, productId = productId, classId = classId, status = status, source = source, requestedBy = actor))
        audit.record(actor, "alias_$status", ENTITY, saved.id, state(saved))
        return saved
    }

    /** Switches a phrase on or off. Switching one on settles its conflict: any other meaning goes off. */
    @Transactional
    open fun setStatus(id: Long, status: String, actor: Long): MatchAlias {
        require(status == ACTIVE || status == "off") { "A synonym is switched to 'active' or 'off'" }
        val before = repo.findById(id).orElseThrow { NoSuchElementException("Synonym $id not found") }
        if (before.status == status) return before
        // Off first, and written out: the database allows one active meaning at any moment.
        if (status == ACTIVE) repo.findByAlias(before.alias).filter { it.id != id && it.status == ACTIVE }.forEach { change(it, "off", actor) }
        return change(before, status, actor)
    }

    private fun change(alias: MatchAlias, status: String, actor: Long): MatchAlias {
        val saved = repo.saveAndFlush(alias.copy(status = status, version = alias.version + 1, updatedAt = Instant.now()))
        audit.record(actor, "alias_$status", ENTITY, alias.id, mapOf("before" to state(alias), "after" to state(saved)))
        return saved
    }

    private fun state(a: MatchAlias) = mapOf("alias" to a.alias, "productId" to a.productId, "classId" to a.classId, "status" to a.status, "version" to a.version)

    companion object {
        const val ENTITY = "match_alias"
        const val ACTIVE = "active"
        private val ORDER = listOf("conflict", "pending", ACTIVE, "off")

        /** One plain word would claim every line that contains it: "breaker" is not the name of one product. */
        fun checked(text: String): String {
            val alias = phrase(text)
            require(alias.length in 4..500 && (' ' in alias || alias.any(Char::isDigit))) { "A synonym needs at least two words, or a word with a number in it" }
            return alias
        }
    }
}

/** Looks phrases up in a line, as whole words. The longest wins; two equally long that disagree say nothing. */
class KnownPhrases(private val aliases: List<MatchAlias>) {
    fun product(text: String): Pair<Long, String>? = find(text) { it.productId }
    fun productClass(text: String): Long? = find(text) { it.classId }?.first

    private fun find(text: String, target: (MatchAlias) -> Long?): Pair<Long, String>? {
        if (aliases.isEmpty()) return null
        val line = " ${phrase(text)} "
        val hits = aliases.filter { target(it) != null && " ${it.alias} " in line }
        val longest = hits.filter { it.alias.length == hits.maxOf { h -> h.alias.length } }
        return longest.map { target(it)!! to it.alias }.distinctBy { it.first }.singleOrNull()
    }
}
