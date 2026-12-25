package com.rfp.repository

import com.rfp.domain.CatalogDiff
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

interface CatalogDiffRepository : JpaRepository<CatalogDiff, Long> {

    fun findByResolution(resolution: CatalogDiff.Resolution, pageable: Pageable): Page<CatalogDiff>

    fun findByResolutionAndChange(
        resolution: CatalogDiff.Resolution,
        change: CatalogDiff.Change,
        pageable: Pageable,
    ): Page<CatalogDiff>

    fun findByIngestIdAndStagedTrueAndResolution(ingestId: Long, resolution: CatalogDiff.Resolution): List<CatalogDiff>

    @Query("select d from CatalogDiff d where d.staged = true and d.resolution = :resolution and d.ingestId in (select i.id from CatalogIngest i where i.supplier.id = :supplierId)")
    fun findStaged(supplierId: Long, resolution: CatalogDiff.Resolution): List<CatalogDiff>

    /** `[ingest, change, is it a price, how many]` for everything that waits. */
    @Query("select d.ingestId, d.change, case when d.field = 'product.price' then true else false end, count(d) from CatalogDiff d where d.staged = true and d.resolution = :resolution group by d.ingestId, d.change, case when d.field = 'product.price' then true else false end")
    fun countStaged(resolution: CatalogDiff.Resolution): List<Array<Any>>

    fun existsByIdAndResolution(id: Long, resolution: CatalogDiff.Resolution): Boolean

    fun findByIngestId(ingestId: Long): List<CatalogDiff>

    fun countByResolution(resolution: CatalogDiff.Resolution): Long

    /**
     * The queue's headline: how many of each kind are waiting. §4.2 A7 measures review rate per principal, and a
     * queue that is growing faster than it is cleared is the signal that a parser or a lexicon needs work before
     * that principal is scaled — not that more reviewers are needed.
     */
    @Query("select d.change, count(d) from CatalogDiff d where d.resolution = :resolution group by d.change")
    fun countByChange(resolution: CatalogDiff.Resolution): List<Array<Any>>
}
