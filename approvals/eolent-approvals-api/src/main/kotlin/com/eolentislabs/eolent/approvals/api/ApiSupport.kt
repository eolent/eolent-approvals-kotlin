package com.eolentislabs.eolent.approvals.api

import com.eolentislabs.eolent.approvals.application.RequestPosition
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.web.api.ListRequest
import java.time.Instant
import java.util.UUID

internal fun invalidParameter(name: String) = ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(name))

// An id that is not a UUID names nothing, like an id of another tenant: the same 404.
internal fun id(text: String): UUID =
    runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text.lowercase() } ?: throw NotFoundException()

/** Newest first is the only order. */
internal fun requireNewestFirst(request: ListRequest) {
    val sort = request.sort.singleOrNull()
    if (sort == null || sort.property != "createdAt" || !sort.descending) throw invalidParameter("sort")
}

/** The cursor's position: the creation time and the id of the last request of the previous page. */
internal fun position(request: ListRequest): RequestPosition? {
    val values = request.after.takeIf { it.isNotEmpty() } ?: return null
    val parsed =
        values.takeIf { it.size == 2 }?.let { (createdAt, id) ->
            runCatching { RequestPosition(Instant.parse(createdAt), UUID.fromString(id)) }.getOrNull()
        }
    return parsed ?: throw invalidParameter("cursor")
}

/** One value of a `filter[name]`, or null when it is not given. */
internal fun ListRequest.single(name: String): String? = equal[name]?.singleOrNull()?.toString()
