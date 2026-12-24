package com.rfp.repository

import com.rfp.domain.TenderWindowCache
import org.springframework.data.jpa.repository.JpaRepository

interface TenderWindowCacheRepository : JpaRepository<TenderWindowCache, Long> {
    fun findByCacheKey(cacheKey: String): TenderWindowCache?
}
