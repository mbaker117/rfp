package com.rfp.tools

import com.rfp.service.matching.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import com.rfp.tenancy.TenantContext
import kotlin.system.measureTimeMillis

/** Times the match index and filter on a real catalog. Runs only with RFP_MATCH_SCALE_DB set to a copy of one. */
@EnabledIfEnvironmentVariable(named = "RFP_MATCH_SCALE_DB", matches = ".+")
class MatchingScale {
    @Test
    fun time() {
        val jdbc = JdbcTemplate(DriverManagerDataSource(System.getenv("RFP_MATCH_SCALE_DB"), "rfp", "rfp"))
        val suppliers = jdbc.queryForList("SELECT DISTINCT supplier_id FROM product", Long::class.java)
        val index = MatchIndex(jdbc)
        var rebuilt = 0
        println("index, first time: ${measureTimeMillis { rebuilt = index.refresh(TenantContext.DEFAULT, suppliers, null) }} ms for $rebuilt products")
        println("index, unchanged:  ${measureTimeMillis { rebuilt = index.refresh(TenantContext.DEFAULT, suppliers, null) }} ms for $rebuilt products")
        val largest = jdbc.queryForObject("SELECT class_id FROM product GROUP BY 1 ORDER BY count(*) DESC LIMIT 1", Long::class.java)!!
        val wanted = Requirement.of(mapOf("power_hp" to 0.5, "voltage_v" to "115", "enclosure" to "Open Drip Proof", "phase" to 1), null, emptyMap())
        var pool = emptyList<Candidate>()
        println("filter, class of ${jdbc.queryForObject("SELECT count(*) FROM product WHERE class_id = $largest", Int::class.java)}: " +
            "${measureTimeMillis { pool = HardFilter(jdbc).pool(Scope(TenantContext.DEFAULT, suppliers, listOf(largest)), wanted) }} ms, ${pool.count { it.eligible }} eligible")
        val retriever = ProductRetriever(jdbc, com.rfp.service.embedding.EmbeddingClient())
        val text = "Split phase motor 1/2 HP 1725 RPM open drip proof, Dayton 6K402"
        var order = emptyList<Candidate>()
        println("order, ${pool.size} products: ${measureTimeMillis { order = retriever.order(TenantContext.DEFAULT, text, pool).order }} ms, ${order.size} left")
        println("search, whole catalog: ${measureTimeMillis { retriever.search(TenantContext.DEFAULT, suppliers, text) }} ms, first: " +
            jdbc.queryForObject("SELECT name || ' / ' || coalesce(mpn, '') FROM product WHERE id = ?", String::class.java, retriever.search(TenantContext.DEFAULT, suppliers, text).first()))
    }
}
