package com.rfp.controller

import com.rfp.domain.*
import com.rfp.repository.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class LlmCostDbTest(
    @Autowired val calls: LlmCallRepository, @Autowired val tenders: TenderRepository, @Autowired val lines: TenderLineRepository, @Autowired val users: AppUserRepository,
    @Autowired val suppliers: SupplierRepository, @Autowired val ingests: CatalogIngestRepository,
) {
    @Test
    fun `spend is told per task, per tender line and per catalog product`() {
        val tag = UUID.randomUUID().toString().take(8)
        val user = users.save(AppUser(username = "u-$tag", passwordHash = "x"))
        val (dear, cheap) = listOf("2", "10").map { b -> tenders.save(Tender(userId = user.id, filename = "$b-$tag.xlsx", fileType = "xlsx", budgetUsd = BigDecimal(b))) }
        repeat(4) { lines.save(TenderLine(tender = dear, rawText = "row $it")) }
        val ingest = ingests.save(CatalogIngest(supplier = suppliers.save(Supplier(name = "S-$tag")), kind = "admin_upload", filename = "c.pdf", itemsFound = 50))
        fun call(task: String, usd: String?, tender: Long? = null, import: Long? = null, cached: Int = 0, at: Instant = Instant.now(), failed: Boolean = false) = calls.save(LlmCall(task = "$task-$tag", model = "m", provider = "p",
            inputTokens = 100, cachedTokens = cached, outputTokens = 10, costUsd = usd?.let(::BigDecimal), tenderId = tender, ingestId = import, createdAt = at, failed = failed))
        call("read", "1.5", dear.id, cached = 300); call("read", "0.5", dear.id, failed = true); call("rank", "1", cheap.id); call("rank", null, cheap.id)
        call("catalog", "5", import = ingest.id); call("read", "99", dear.id, at = Instant.now().minusSeconds(40L * 86_400))

        val cost = LlmCostController(calls).cost(30)

        val read = cost.tasks.single { it.task == "read-$tag" }
        assertThat(listOf(read.calls, read.failed, read.inputTokens)).containsExactly(2L, 1L, 500L)
        assertThat(read.cachedShare).isEqualTo(0.6)
        assertThat(read.usd).isEqualByComparingTo("2")
        assertThat(cost.tasks.single { it.task == "rank-$tag" }.unpriced).isEqualTo(1)
        val tender = cost.tenders.top.single { it.id == dear.id }
        assertThat(tender.usd).isEqualByComparingTo("2")
        assertThat(tender.perItem).isEqualByComparingTo("0.5")
        assertThat(cost.tenders.overBudget).isGreaterThanOrEqualTo(1)
        assertThat(cost.tenders.top.single { it.id == cheap.id }.let { it.items to it.perItem }).isEqualTo(0L to null)
        assertThat(cost.imports.top.single { it.id == ingest.id }.perItem).isEqualByComparingTo("0.1")
        assertThat(LlmCostController(calls).cost(60).tenders.top.single { it.id == dear.id }.usd).isEqualByComparingTo("101")
    }
}
