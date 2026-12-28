package com.eolentislabs.eolent.approvals.application

import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import java.util.UUID

internal const val MODULE = "approvals"

/** The version of a record: what the API shows as its ETag; a new one with every change. */
internal fun newVersion(): String = UUID.randomUUID().toString().replace("-", "")

internal fun notFound(): Nothing = throw NotFoundException()

internal fun forbidden(): Nothing = throw PlatformException(PlatformErrors.FORBIDDEN)

internal fun unauthenticated(): Nothing = throw PlatformException(PlatformErrors.UNAUTHENTICATED)

/** A condition of the module with its own code and status (see `errors` in `module.json`). */
internal fun refuse(
    code: String,
    status: Int,
    arguments: Map<String, Any?> = emptyMap(),
): Nothing = throw ModuleException(ErrorType(ErrorCode(code), status), arguments = arguments)

/** The validation items of a request, collected and refused together as the platform's validation error. */
internal class Violations {
    private val items = mutableListOf<ValidationItem>()

    private fun pointer(field: String) = ProblemLocation.Pointer("/$field")

    fun invalid(field: String) {
        items += ValidationItem(PlatformErrors.Items.INVALID, pointer(field))
    }

    fun required(field: String) {
        items += ValidationItem(PlatformErrors.Items.REQUIRED, pointer(field))
    }

    fun tooLong(field: String) {
        items += ValidationItem(PlatformErrors.Items.TOO_LONG, pointer(field))
    }

    fun throwIfAny() {
        if (items.isNotEmpty()) throw ValidationException(items.toList())
    }
}

/** A text is bad when it is blank or longer than [max]. */
internal fun String?.isBadText(max: Int): Boolean = isNullOrBlank() || length > max
