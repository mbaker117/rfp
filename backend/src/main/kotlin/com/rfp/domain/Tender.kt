package com.rfp.domain

import jakarta.persistence.*
import java.time.Instant

@Entity @Table(name = "tender")
data class Tender(
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,
    val userId: Long,
    val filename: String,
    val fileType: String,
    val status: String = "uploading",
    /** LLM spend ceiling for this tender (§5.3). The breaker stops the run at 100% and delivers partial results. */
    @Column(name = "budget_usd", nullable = false)
    val budgetUsd: java.math.BigDecimal = java.math.BigDecimal("3.00"),
    val createdAt: Instant = Instant.now()
)
