package com.rfp.repository

import com.rfp.domain.DocumentLetter
import com.rfp.domain.DocumentRevision
import com.rfp.domain.DocumentRevisionFile
import com.rfp.domain.DocumentRevisionFileId
import com.rfp.domain.DocumentSetup
import com.rfp.domain.DocumentTemplate
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

interface DocumentSetupRepository : JpaRepository<DocumentSetup, Long> {
    /** What this user wrote last, to start the next tender with. */
    @Query("select s from DocumentSetup s where s.tenderId in (select t.id from Tender t where t.userId = :userId) order by s.updatedAt desc limit 1")
    fun findLatestOf(@Param("userId") userId: Long): DocumentSetup?
}

interface DocumentRevisionRepository : JpaRepository<DocumentRevision, Long> {
    fun findByTenderIdOrderByRevisionDesc(tenderId: Long): List<DocumentRevision>
}

interface DocumentRevisionFileRepository : JpaRepository<DocumentRevisionFile, DocumentRevisionFileId> {
    fun findByRevisionIdIn(revisionIds: Collection<Long>): List<DocumentRevisionFile>
}

interface DocumentLetterRepository : JpaRepository<DocumentLetter, Long>

interface DocumentTemplateRepository : JpaRepository<DocumentTemplate, Long> {
    fun findByActiveTrueOrderByKindAscLanguageAsc(): List<DocumentTemplate>
}
