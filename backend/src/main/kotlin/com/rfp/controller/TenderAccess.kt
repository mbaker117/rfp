package com.rfp.controller

import com.rfp.domain.Tender
import com.rfp.repository.TenderRepository
import org.springframework.http.HttpStatus
import org.springframework.security.core.Authentication
import org.springframework.web.server.ResponseStatusException

/** The signed-in user's id; `JwtFilter` puts it in the name. */
fun Authentication.userId(): Long = name.toLongOrNull() ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)

/** Tender [id] when it belongs to the signed-in user; 404 when there is none, 403 when it is someone else's. */
fun TenderRepository.ownedBy(id: Long, auth: Authentication): Tender {
    val user = auth.userId()
    val tender = findById(id).orElseThrow { NoSuchElementException("Tender $id not found") }
    if (tender.userId != user) throw ResponseStatusException(HttpStatus.FORBIDDEN)
    return tender
}
