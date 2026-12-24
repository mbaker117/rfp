package com.rfp.repository

import com.rfp.domain.ClassAlias
import com.rfp.domain.ClassEmbedding
import org.springframework.data.jpa.repository.JpaRepository

interface ClassEmbeddingRepository : JpaRepository<ClassEmbedding, Long> {
    fun findByModel(model: String): List<ClassEmbedding>
}

interface ClassAliasRepository : JpaRepository<ClassAlias, Long>
