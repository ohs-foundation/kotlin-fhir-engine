/*
 * Copyright 2026 Open Health Stack Foundation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.ohs.fhir.server

import co.touchlab.kermit.Logger
import dev.ohs.fhir.engine.db.ResourceNotFoundException
import dev.ohs.fhir.model.r4.Enumeration
import dev.ohs.fhir.model.r4.OperationOutcome
import dev.ohs.fhir.model.r4.String as FhirString
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respondText

private val logger = Logger.withTag("FhirServer")

/** HTTP-level FHIR error translated into an [OperationOutcome] response. */
class FhirHttpException(
  val status: HttpStatusCode,
  val issueType: OperationOutcome.IssueType,
  override val message: String,
  cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Creates a FHIR R4 [OperationOutcome] with a single issue. */
internal fun operationOutcome(
  severity: OperationOutcome.IssueSeverity,
  code: OperationOutcome.IssueType,
  diagnostics: String,
): OperationOutcome =
  OperationOutcome(
    issue =
      listOf(
        OperationOutcome.Issue(
          severity = Enumeration(value = severity),
          code = Enumeration(value = code),
          diagnostics = FhirString(value = diagnostics),
        ),
      ),
  )

internal suspend fun ApplicationCall.respondOperationOutcome(
  status: HttpStatusCode,
  code: OperationOutcome.IssueType,
  diagnostics: String,
  severity: OperationOutcome.IssueSeverity = OperationOutcome.IssueSeverity.Error,
) {
  val outcome = operationOutcome(severity, code, diagnostics)
  respondText(
    text = encodeResource(outcome),
    contentType = FhirJsonContentType,
    status = status,
  )
}

/**
 * Installs Ktor [StatusPages] mapping exceptions to FHIR [OperationOutcome] responses without
 * exposing internal stack traces or database errors to clients.
 */
internal fun Application.installFhirStatusPages() {
  install(StatusPages) {
    exception<FhirHttpException> { call, cause ->
      if (cause.status.value >= 500) {
        logger.e(cause) { "FHIR server error: ${cause.message}" }
      }
      call.respondOperationOutcome(
        status = cause.status,
        code = cause.issueType,
        diagnostics = cause.message,
      )
    }
    exception<ResourceNotFoundException> { call, _ ->
      call.respondOperationOutcome(
        status = HttpStatusCode.NotFound,
        code = OperationOutcome.IssueType.Not_Found,
        diagnostics = "Resource not found.",
      )
    }
    exception<IllegalArgumentException> { call, cause ->
      logger.w(cause) { "Invalid FHIR request argument" }
      call.respondOperationOutcome(
        status = HttpStatusCode.BadRequest,
        code = OperationOutcome.IssueType.Invalid,
        diagnostics = "Invalid request parameters.",
      )
    }
    exception<Throwable> { call, cause ->
      logger.e(cause) { "Unhandled error while processing FHIR request" }
      call.respondOperationOutcome(
        status = HttpStatusCode.InternalServerError,
        code = OperationOutcome.IssueType.Exception,
        diagnostics = "Internal server error.",
        severity = OperationOutcome.IssueSeverity.Fatal,
      )
    }
  }
}
