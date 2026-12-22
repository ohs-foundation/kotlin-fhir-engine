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

import dev.ohs.fhir.model.r4.OperationOutcome
import dev.ohs.fhir.model.r4.Resource
import dev.ohs.fhir.model.r4.terminologies.ResourceType
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** Shared FHIR R4 JSON serializer. */
val FhirJson: Json = Json {
  explicitNulls = false
  encodeDefaults = false
}

val FhirJsonContentType: ContentType =
  ContentType("application", "fhir+json").withCharset(Charsets.UTF_8)

val JsonPatchContentType: ContentType = ContentType("application", "json-patch+json")

/** FHIR R4 `id` datatype regex: `[A-Za-z0-9\-\.]{1,64}`. */
private val FHIR_ID_REGEX = Regex("^[A-Za-z0-9\\-.]{1,64}$")

private val RESOURCE_TYPE_BY_NAME: Map<String, ResourceType> =
  ResourceType.entries.associateBy { it.name }

/** Resolves a FHIR R4 [ResourceType] against a strict allow-list. */
internal fun parseResourceType(raw: String): ResourceType =
  RESOURCE_TYPE_BY_NAME[raw]
    ?: throw FhirHttpException(
      status = HttpStatusCode.NotFound,
      issueType = OperationOutcome.IssueType.Not_Supported,
      message = "Unsupported FHIR resource type: '$raw'.",
    )

/** Validates a FHIR logical resource ID against the R4 `id` grammar. */
internal fun validateResourceId(raw: String): String {
  if (!FHIR_ID_REGEX.matches(raw)) {
    throw FhirHttpException(
      status = HttpStatusCode.BadRequest,
      issueType = OperationOutcome.IssueType.Invalid,
      message = "Invalid FHIR resource id. Must match [A-Za-z0-9\\-.]{1,64}.",
    )
  }
  return raw
}

/**
 * Current UTC timestamp truncated to whole seconds.
 *
 * Whole-second precision avoids fractional-second indexing issues in the engine's current dateTime
 * indexer (see docs/known-issues.md #124).
 */
internal fun nowWholeSeconds(): Instant = Instant.fromEpochSeconds(Clock.System.now().epochSeconds)

/** Computes the next sequential versionId for a resource. */
internal fun nextVersionId(existing: Resource?): String {
  val current = existing?.meta?.versionId?.value?.toLongOrNull() ?: 0L
  return (current + 1L).toString()
}

/** Formats a FHIR weak ETag header value (`W/"<versionId>"`). */
internal fun formatWeakETag(versionId: String): String = "W/\"$versionId\""

/** Extracts the raw versionId from a strong or weak ETag / `If-Match` header value. */
internal fun parseETagVersion(headerValue: String): String {
  val trimmed = headerValue.trim().removePrefix("W/").removePrefix("w/")
  return trimmed.removeSurrounding("\"")
}

/**
 * Returns a copy of this [Resource] with `id`, `meta.versionId`, and `meta.lastUpdated` set.
 * Round-trips through FHIR JSON because `kotlin-fhir` [Resource] models are immutable.
 */
internal fun Resource.withServerMeta(
  id: String,
  versionId: String,
  lastUpdated: Instant,
): Resource {
  val obj = FhirJson.parseToJsonElement(FhirJson.encodeToString(this)).jsonObject.toMutableMap()
  val meta = (obj["meta"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
  meta["versionId"] = JsonPrimitive(versionId)
  meta["lastUpdated"] = JsonPrimitive(lastUpdated.toString())
  obj["id"] = JsonPrimitive(id)
  obj["meta"] = JsonObject(meta)
  return FhirJson.decodeFromString(JsonObject(obj).toString())
}

/** Encodes a [Resource] as FHIR JSON. */
internal fun encodeResource(resource: Resource): String =
  FhirJson.encodeToString(Resource.serializer(), resource)

/** Decodes a JSON string into a FHIR [Resource], mapping parse failures to 400 Bad Request. */
internal fun decodeResource(body: String): Resource {
  if (body.isBlank()) {
    throw FhirHttpException(
      status = HttpStatusCode.BadRequest,
      issueType = OperationOutcome.IssueType.Invalid,
      message = "Request body must not be empty.",
    )
  }
  return try {
    FhirJson.decodeFromString(Resource.serializer(), body)
  } catch (e: Exception) {
    throw FhirHttpException(
      status = HttpStatusCode.BadRequest,
      issueType = OperationOutcome.IssueType.Structure,
      message = "Invalid FHIR R4 JSON resource payload.",
      cause = e,
    )
  }
}
