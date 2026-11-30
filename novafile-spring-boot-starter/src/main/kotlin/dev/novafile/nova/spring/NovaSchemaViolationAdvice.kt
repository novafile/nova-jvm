package dev.novafile.nova.spring

import dev.novafile.nova.schema.Issue
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

/**
 * Answers a request body that violates its declared NOVA schema with 400 and an RFC 9457 problem detail whose
 * `issues` property lists every violation with its path (§6.4), e.g. `{"path": "services[1].port", "message": "…"}`.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class NovaSchemaViolationAdvice {
    @ExceptionHandler(NovaSchemaViolationException::class)
    fun schemaViolation(e: NovaSchemaViolationException): ProblemDetail = problem(e.issues)

    @ExceptionHandler(NovaReactiveSchemaViolationException::class)
    fun reactiveSchemaViolation(e: NovaReactiveSchemaViolationException): ProblemDetail = problem(e.issues)

    private fun problem(issues: List<Issue>): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "The NOVA body does not satisfy its schema (${issues.size} issue${if (issues.size == 1) "" else "s"}).").apply {
            title = "NOVA schema violation"
            setProperty("issues", issues.map { mapOf("path" to it.path.toString(), "message" to it.message) })
        }
}
