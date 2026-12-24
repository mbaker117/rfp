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
