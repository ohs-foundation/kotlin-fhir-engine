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

import dev.ohs.fhir.engine.FhirEngine
import dev.ohs.fhir.engine.db.ResourceNotFoundException
import dev.ohs.fhir.engine.resourceType
import dev.ohs.fhir.model.r4.Binary
import dev.ohs.fhir.model.r4.Boolean as FhirBoolean
import dev.ohs.fhir.model.r4.Bundle
import dev.ohs.fhir.model.r4.CapabilityStatement
import dev.ohs.fhir.model.r4.Code
import dev.ohs.fhir.model.r4.DateTime
import dev.ohs.fhir.model.r4.Enumeration
import dev.ohs.fhir.model.r4.FhirDateTime
import dev.ohs.fhir.model.r4.Instant as FhirInstant
import dev.ohs.fhir.model.r4.OperationOutcome
import dev.ohs.fhir.model.r4.Resource
import dev.ohs.fhir.model.r4.String as FhirString
import dev.ohs.fhir.model.r4.UnsignedInt
import dev.ohs.fhir.model.r4.Uri
import dev.ohs.fhir.model.r4.terminologies.FHIRVersion
import dev.ohs.fhir.model.r4.terminologies.PublicationStatus
import dev.ohs.fhir.model.r4.terminologies.ResourceType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.encodeURLQueryComponent
import io.ktor.http.parseQueryString
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.utils.io.readRemaining
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid
import kotlinx.io.readByteArray
import kotlinx.serialization.json.jsonObject

/**
 * Configures a complete Ktor [Application] as a skeleton FHIR R4 server backed by [engine].
 *
 * Installs security response headers (`X-Content-Type-Options`, `X-Frame-Options`, `Cache-Control`,
 * `Content-Security-Policy`), FHIR [OperationOutcome] error handling, and FHIR R4 routes.
 *
 * TODO(security): Authentication, authorization, rate limiting, and TLS are intentionally not
 *   installed here so host applications can supply their own Ktor plugins (e.g., SMART on FHIR /
 *   OAuth2 / JWT). Do not expose directly to untrusted networks without adding them.
 */
fun Application.configureFhirServer(
  engine: FhirEngine,
  config: FhirServerConfig = FhirServerConfig(),
) {
  install(DefaultHeaders) {
    header("X-Content-Type-Options", "nosniff")
    header("X-Frame-Options", "DENY")
    header("Cache-Control", "no-store")
    header("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
  }
  installFhirStatusPages()
  routing { fhirServer(engine, config) }
}

/**
 * Mounts skeleton FHIR R4 routes onto an existing Ktor [Route] (for example, inside an
 * `authenticate(...)` or `route("/fhir")` block).
 */
fun Route.fhirServer(
  engine: FhirEngine,
  config: FhirServerConfig = FhirServerConfig(),
) {
  val service = FhirServerService(engine, config)

  get("/metadata") {
    val capability = service.buildCapabilityStatement()
    call.respondFhir(capability, HttpStatusCode.OK)
  }

  post {
    val body = call.readBoundedBody(config.maxRequestBodyBytes)
    val resource = decodeResource(body)
    val bundle =
      resource as? Bundle
        ?: throw FhirHttpException(
          status = HttpStatusCode.BadRequest,
          issueType = OperationOutcome.IssueType.Invalid,
          message = "Root POST requires a FHIR Bundle resource.",
        )
    val responseBundle = service.processBundle(bundle)
    call.respondFhir(responseBundle, HttpStatusCode.OK)
  }

  post("/") {
    val body = call.readBoundedBody(config.maxRequestBodyBytes)
    val resource = decodeResource(body)
    val bundle =
      resource as? Bundle
        ?: throw FhirHttpException(
          status = HttpStatusCode.BadRequest,
          issueType = OperationOutcome.IssueType.Invalid,
          message = "Root POST requires a FHIR Bundle resource.",
        )
    val responseBundle = service.processBundle(bundle)
    call.respondFhir(responseBundle, HttpStatusCode.OK)
  }

  get("/{type}") {
    val resourceType = parseResourceType(call.parameters["type"].orEmpty())
    val bundle = service.search(resourceType, call.request.queryParameters)
    call.respondFhir(bundle, HttpStatusCode.OK)
  }

  post("/{type}/_search") {
    val resourceType = parseResourceType(call.parameters["type"].orEmpty())
    val formParams = call.receiveParameters()
    val merged =
      Parameters.build {
        appendAll(call.request.queryParameters)
        appendAll(formParams)
      }
    val bundle = service.search(resourceType, merged)
    call.respondFhir(bundle, HttpStatusCode.OK)
  }

  post("/{type}") {
    val resourceType = parseResourceType(call.parameters["type"].orEmpty())
    val body = call.readBoundedBody(config.maxRequestBodyBytes)
    val resource = decodeResource(body)
    val created = service.create(resourceType, resource)
    val versionId = created.meta?.versionId?.value ?: "1"
    call.response.header(
      HttpHeaders.Location,
      service.resourceLocation(resourceType, created.id!!, versionId),
    )
    call.response.header(HttpHeaders.ETag, formatWeakETag(versionId))
    call.respondFhir(created, HttpStatusCode.Created)
  }

  get("/{type}/{id}") {
    val resourceType = parseResourceType(call.parameters["type"].orEmpty())
    val id = validateResourceId(call.parameters["id"].orEmpty())
    val resource = service.read(resourceType, id)
    resource.meta?.versionId?.value?.let {
      call.response.header(HttpHeaders.ETag, formatWeakETag(it))
    }
    call.respondFhir(resource, HttpStatusCode.OK)
  }

  put("/{type}/{id}") {
    val resourceType = parseResourceType(call.parameters["type"].orEmpty())
    val id = validateResourceId(call.parameters["id"].orEmpty())
    val body = call.readBoundedBody(config.maxRequestBodyBytes)
    val resource = decodeResource(body)
    val ifMatch = call.request.headers[HttpHeaders.IfMatch]
    val (saved, created) = service.upsert(resourceType, id, resource, ifMatch)
    val versionId = saved.meta?.versionId?.value ?: "1"
    call.response.header(
      HttpHeaders.Location,
      service.resourceLocation(resourceType, id, versionId),
    )
    call.response.header(HttpHeaders.ETag, formatWeakETag(versionId))
    call.respondFhir(saved, if (created) HttpStatusCode.Created else HttpStatusCode.OK)
  }

  patch("/{type}/{id}") {
    val resourceType = parseResourceType(call.parameters["type"].orEmpty())
    val id = validateResourceId(call.parameters["id"].orEmpty())
    val contentType = call.request.contentType()
    if (!contentType.match(JsonPatchContentType)) {
      throw FhirHttpException(
        status = HttpStatusCode.UnsupportedMediaType,
        issueType = OperationOutcome.IssueType.Not_Supported,
        message = "PATCH requires Content-Type 'application/json-patch+json'.",
      )
    }
    val patchBody = call.readBoundedBody(config.maxRequestBodyBytes)
    val ifMatch = call.request.headers[HttpHeaders.IfMatch]
    val patched = service.patch(resourceType, id, patchBody, ifMatch)
    val versionId = patched.meta?.versionId?.value ?: "1"
    call.response.header(HttpHeaders.ETag, formatWeakETag(versionId))
    call.respondFhir(patched, HttpStatusCode.OK)
  }

  delete("/{type}/{id}") {
    val resourceType = parseResourceType(call.parameters["type"].orEmpty())
    val id = validateResourceId(call.parameters["id"].orEmpty())
    val ifMatch = call.request.headers[HttpHeaders.IfMatch]
    service.delete(resourceType, id, ifMatch)
    call.respond(HttpStatusCode.NoContent)
  }
}

private suspend fun ApplicationCall.respondFhir(resource: Resource, status: HttpStatusCode) {
  respondText(
    text = encodeResource(resource),
    contentType = FhirJsonContentType,
    status = status,
  )
}

private suspend fun ApplicationCall.readBoundedBody(maxBytes: Long): String {
  val channel = receiveChannel()
  val packet = channel.readRemaining(maxBytes + 1L)
  val bytes = packet.readByteArray()
  if (bytes.size > maxBytes) {
    throw FhirHttpException(
      status = HttpStatusCode.PayloadTooLarge,
      issueType = OperationOutcome.IssueType.Too_Costly,
      message = "Request payload exceeds maximum allowed size of $maxBytes bytes.",
    )
  }
  return bytes.decodeToString()
}

/** Core FHIR REST operations executed against [FhirEngine]. */
internal class FhirServerService(
  private val engine: FhirEngine,
  private val config: FhirServerConfig,
) {

  fun buildCapabilityStatement(): CapabilityStatement {
    val now = nowWholeSeconds().toString()
    val supportedInteractions =
      listOf(
          CapabilityStatement.TypeRestfulInteraction.Read,
          CapabilityStatement.TypeRestfulInteraction.Update,
          CapabilityStatement.TypeRestfulInteraction.Patch,
          CapabilityStatement.TypeRestfulInteraction.Delete,
          CapabilityStatement.TypeRestfulInteraction.Create,
          CapabilityStatement.TypeRestfulInteraction.Search_Type,
        )
        .map { CapabilityStatement.Rest.Resource.Interaction(code = Enumeration(value = it)) }

    return CapabilityStatement(
      status = Enumeration(value = PublicationStatus.Active),
      date = DateTime(value = FhirDateTime.fromString(now)),
      kind = Enumeration(value = CapabilityStatement.CapabilityStatementKind.Instance),
      software =
        CapabilityStatement.Software(
          name = FhirString(value = config.serverName),
          version = FhirString(value = config.serverVersion),
        ),
      fhirVersion = Enumeration(value = FHIRVersion._4_0_1),
      format = listOf(Code(value = "json"), Code(value = "application/fhir+json")),
      rest =
        listOf(
          CapabilityStatement.Rest(
            mode = Enumeration(value = CapabilityStatement.RestfulCapabilityMode.Server),
            resource =
              ResourceType.entries.map { resourceType ->
                CapabilityStatement.Rest.Resource(
                  type = Enumeration(value = resourceType),
                  interaction = supportedInteractions,
                  versioning =
                    Enumeration(value = CapabilityStatement.ResourceVersionPolicy.Versioned),
                  readHistory = FhirBoolean(value = false),
                  updateCreate = FhirBoolean(value = true),
                )
              },
            interaction =
              listOf(
                CapabilityStatement.Rest.Interaction(
                  code =
                    Enumeration(value = CapabilityStatement.SystemRestfulInteraction.Transaction),
                ),
                CapabilityStatement.Rest.Interaction(
                  code = Enumeration(value = CapabilityStatement.SystemRestfulInteraction.Batch),
                ),
              ),
          ),
        ),
    )
  }

  suspend fun create(resourceType: ResourceType, resource: Resource): Resource {
    ensureMatchingResourceType(resourceType, resource)
    val id = Uuid.random().toString()
    val stamped = resource.withServerMeta(id = id, versionId = "1", lastUpdated = nowWholeSeconds())
    engine.create(stamped)
    return stamped
  }

  suspend fun read(resourceType: ResourceType, id: String): Resource = engine.get(resourceType, id)

  suspend fun upsert(
    resourceType: ResourceType,
    id: String,
    resource: Resource,
    ifMatch: String? = null,
  ): Pair<Resource, Boolean> {
    ensureMatchingResourceType(resourceType, resource)
    if (resource.id != null && resource.id != id) {
      throw FhirHttpException(
        status = HttpStatusCode.BadRequest,
        issueType = OperationOutcome.IssueType.Invalid,
        message = "Resource id '${resource.id}' does not match path id '$id'.",
      )
    }

    var created = false
    lateinit var saved: Resource
    engine.withTransaction {
      val existing = findOrNull(resourceType, id)
      if (ifMatch != null) {
        verifyIfMatch(existing, ifMatch)
      }
      val versionId = nextVersionId(existing)
      saved =
        resource.withServerMeta(id = id, versionId = versionId, lastUpdated = nowWholeSeconds())
      if (existing == null) {
        create(saved)
        created = true
      } else {
        update(saved)
      }
    }
    return saved to created
  }

  suspend fun patch(
    resourceType: ResourceType,
    id: String,
    patchBody: String,
    ifMatch: String? = null,
  ): Resource {
    lateinit var saved: Resource
    engine.withTransaction {
      val existing = get(resourceType, id)
      if (ifMatch != null) {
        verifyIfMatch(existing, ifMatch)
      }
      val currentJson = FhirJson.parseToJsonElement(encodeResource(existing)).jsonObject
      val patchedJson = JsonPatch.apply(currentJson, patchBody, config.maxPatchOperations)
      val patchedResource =
        try {
          FhirJson.decodeFromString(Resource.serializer(), patchedJson.toString())
        } catch (e: Exception) {
          throw FhirHttpException(
            status = HttpStatusCode.UnprocessableEntity,
            issueType = OperationOutcome.IssueType.Structure,
            message = "Patched resource is not valid FHIR R4.",
            cause = e,
          )
        }
      val versionId = nextVersionId(existing)
      saved =
        patchedResource.withServerMeta(
          id = id,
          versionId = versionId,
          lastUpdated = nowWholeSeconds(),
        )
      update(saved)
    }
    return saved
  }

  suspend fun delete(resourceType: ResourceType, id: String, ifMatch: String? = null) {
    engine.withTransaction {
      if (ifMatch != null) {
        val existing = findOrNull(resourceType, id)
        if (existing != null) {
          verifyIfMatch(existing, ifMatch)
        }
      }
      delete(resourceType, id)
    }
  }

  suspend fun search(resourceType: ResourceType, parameters: Parameters): Bundle {
    val parsed = SearchQueryParser.parse(resourceType, parameters, config)
    val total = engine.count(parsed.countSearch).toInt()
    val results =
      if (parsed.summaryCountOnly || parsed.count == 0) {
        emptyList()
      } else {
        engine.search<Resource>(parsed.pageSearch)
      }

    val links = buildSearchLinks(resourceType, parameters, parsed, total)
    val entries =
      results.map { result ->
        val res = result.resource
        Bundle.Entry(
          fullUrl = res.id?.let { Uri(value = resourceFullUrl(resourceType, it)) },
          resource = res,
          search = Bundle.Entry.Search(mode = Enumeration(value = Bundle.SearchEntryMode.Match)),
        )
      }

    return Bundle(
      type = Enumeration(value = Bundle.BundleType.Searchset),
      total = UnsignedInt(value = total),
      link = links,
      entry = entries,
    )
  }

  suspend fun processBundle(bundle: Bundle): Bundle {
    val bundleType = bundle.type.value
    if (bundleType != Bundle.BundleType.Transaction && bundleType != Bundle.BundleType.Batch) {
      throw FhirHttpException(
        status = HttpStatusCode.BadRequest,
        issueType = OperationOutcome.IssueType.Invalid,
        message = "Only 'transaction' and 'batch' Bundles are supported.",
      )
    }
    if (bundle.entry.size > config.maxBundleEntries) {
      throw FhirHttpException(
        status = HttpStatusCode.BadRequest,
        issueType = OperationOutcome.IssueType.Too_Costly,
        message = "Bundle exceeds maximum allowed entries (${config.maxBundleEntries}).",
      )
    }

    return if (bundleType == Bundle.BundleType.Transaction) {
      val responseEntries = mutableListOf<Bundle.Entry>()
      engine.withTransaction {
        for (entry in bundle.entry) {
          responseEntries.add(executeBundleEntry(entry))
        }
      }
      Bundle(
        type = Enumeration(value = Bundle.BundleType.Transaction_Response),
        entry = responseEntries,
      )
    } else {
      val responseEntries =
        bundle.entry.map { entry ->
          try {
            executeBundleEntry(entry)
          } catch (e: FhirHttpException) {
            Bundle.Entry(
              response =
                Bundle.Entry.Response(
                  status = FhirString(value = "${e.status.value} ${e.status.description}"),
                  outcome =
                    operationOutcome(
                      OperationOutcome.IssueSeverity.Error,
                      e.issueType,
                      e.message,
                    ),
                ),
            )
          } catch (_: ResourceNotFoundException) {
            Bundle.Entry(
              response =
                Bundle.Entry.Response(
                  status = FhirString(value = "404 Not Found"),
                  outcome =
                    operationOutcome(
                      OperationOutcome.IssueSeverity.Error,
                      OperationOutcome.IssueType.Not_Found,
                      "Resource not found.",
                    ),
                ),
            )
          }
        }
      Bundle(
        type = Enumeration(value = Bundle.BundleType.Batch_Response),
        entry = responseEntries,
      )
    }
  }

  private suspend fun executeBundleEntry(entry: Bundle.Entry): Bundle.Entry {
    val request =
      entry.request
        ?: throw FhirHttpException(
          status = HttpStatusCode.BadRequest,
          issueType = OperationOutcome.IssueType.Invalid,
          message = "Bundle entry is missing 'request'.",
        )
    val verb =
      request.method.value
        ?: throw FhirHttpException(
          status = HttpStatusCode.BadRequest,
          issueType = OperationOutcome.IssueType.Invalid,
          message = "Bundle entry request is missing 'method'.",
        )
    val rawUrl = request.url.value.orEmpty().trimStart('/')
    val urlPath = rawUrl.substringBefore("?")
    val queryString = rawUrl.substringAfter("?", missingDelimiterValue = "")
    val pathSegments = urlPath.split("/").filter { it.isNotEmpty() }
    if (pathSegments.isEmpty()) {
      throw FhirHttpException(
        status = HttpStatusCode.BadRequest,
        issueType = OperationOutcome.IssueType.Invalid,
        message = "Bundle entry request url '$rawUrl' is invalid.",
      )
    }

    val resourceType = parseResourceType(pathSegments[0])
    val ifMatch = request.ifMatch?.value

    return when (verb) {
      Bundle.HTTPVerb.Post -> {
        val res =
          entry.resource
            ?: throw FhirHttpException(
              status = HttpStatusCode.BadRequest,
              issueType = OperationOutcome.IssueType.Invalid,
              message = "POST Bundle entry requires 'resource'.",
            )
        val created = create(resourceType, res)
        bundleResponseEntry(HttpStatusCode.Created, resourceType, created)
      }
      Bundle.HTTPVerb.Put -> {
        val id = validateResourceId(pathSegments.getOrNull(1).orEmpty())
        val res =
          entry.resource
            ?: throw FhirHttpException(
              status = HttpStatusCode.BadRequest,
              issueType = OperationOutcome.IssueType.Invalid,
              message = "PUT Bundle entry requires 'resource'.",
            )
        val (saved, created) = upsert(resourceType, id, res, ifMatch)
        val status = if (created) HttpStatusCode.Created else HttpStatusCode.OK
        bundleResponseEntry(status, resourceType, saved)
      }
      Bundle.HTTPVerb.Patch -> {
        val id = validateResourceId(pathSegments.getOrNull(1).orEmpty())
        val binary =
          entry.resource as? Binary
            ?: throw FhirHttpException(
              status = HttpStatusCode.BadRequest,
              issueType = OperationOutcome.IssueType.Invalid,
              message = "PATCH Bundle entry requires a Binary resource with JSON Patch data.",
            )
        val encoded =
          binary.data?.value
            ?: throw FhirHttpException(
              status = HttpStatusCode.BadRequest,
              issueType = OperationOutcome.IssueType.Invalid,
              message = "PATCH Binary resource is missing base64 'data'.",
            )
        val patchJson =
          try {
            Base64.decode(encoded).decodeToString()
          } catch (e: Exception) {
            throw FhirHttpException(
              status = HttpStatusCode.BadRequest,
              issueType = OperationOutcome.IssueType.Invalid,
              message = "Invalid base64 encoding in PATCH Binary resource.",
              cause = e,
            )
          }
        val patched = patch(resourceType, id, patchJson, ifMatch)
        bundleResponseEntry(HttpStatusCode.OK, resourceType, patched)
      }
      Bundle.HTTPVerb.Delete -> {
        val id = validateResourceId(pathSegments.getOrNull(1).orEmpty())
        delete(resourceType, id, ifMatch)
        Bundle.Entry(
          response = Bundle.Entry.Response(status = FhirString(value = "204 No Content")),
        )
      }
      Bundle.HTTPVerb.Get -> {
        if (pathSegments.size == 1) {
          val params = parseQueryString(queryString)
          val resultBundle = search(resourceType, params)
          Bundle.Entry(
            resource = resultBundle,
            response = Bundle.Entry.Response(status = FhirString(value = "200 OK")),
          )
        } else {
          val id = validateResourceId(pathSegments[1])
          val found = read(resourceType, id)
          bundleResponseEntry(HttpStatusCode.OK, resourceType, found)
        }
      }
      else ->
        throw FhirHttpException(
          status = HttpStatusCode.MethodNotAllowed,
          issueType = OperationOutcome.IssueType.Not_Supported,
          message = "HTTP method $verb is not supported in Bundle entries.",
        )
    }
  }

  private fun bundleResponseEntry(
    status: HttpStatusCode,
    resourceType: ResourceType,
    resource: Resource,
  ): Bundle.Entry {
    val id = resource.id.orEmpty()
    val versionId = resource.meta?.versionId?.value ?: "1"
    val lastUpdated = resource.meta?.lastUpdated?.value?.let { FhirInstant(value = it) }
    return Bundle.Entry(
      resource = resource,
      response =
        Bundle.Entry.Response(
          status = FhirString(value = "${status.value} ${status.description}"),
          location = Uri(value = resourceLocation(resourceType, id, versionId)),
          etag = FhirString(value = formatWeakETag(versionId)),
          lastModified = lastUpdated,
        ),
    )
  }

  private fun ensureMatchingResourceType(expected: ResourceType, resource: Resource) {
    if (resource.resourceType != expected.name) {
      throw FhirHttpException(
        status = HttpStatusCode.BadRequest,
        issueType = OperationOutcome.IssueType.Invalid,
        message =
          "Resource type '${resource.resourceType}' does not match endpoint '${expected.name}'.",
      )
    }
  }

  private suspend fun FhirEngine.findOrNull(type: ResourceType, id: String): Resource? =
    try {
      get(type, id)
    } catch (_: ResourceNotFoundException) {
      null
    }

  private fun verifyIfMatch(existing: Resource?, ifMatchHeader: String) {
    val expectedVersion = parseETagVersion(ifMatchHeader)
    val currentVersion = existing?.meta?.versionId?.value
    if (currentVersion == null || currentVersion != expectedVersion) {
      throw FhirHttpException(
        status = HttpStatusCode.PreconditionFailed,
        issueType = OperationOutcome.IssueType.Conflict,
        message = "If-Match precondition failed.",
      )
    }
  }

  fun resourceLocation(type: ResourceType, id: String, versionId: String): String {
    val relative = "${type.name}/$id/_history/$versionId"
    val base = config.baseUrl?.trimEnd('/') ?: return relative
    return "$base/$relative"
  }

  private fun resourceFullUrl(type: ResourceType, id: String): String {
    val relative = "${type.name}/$id"
    val base = config.baseUrl?.trimEnd('/') ?: return relative
    return "$base/$relative"
  }

  private fun buildSearchLinks(
    resourceType: ResourceType,
    parameters: Parameters,
    parsed: ParsedSearch,
    total: Int,
  ): List<Bundle.Link> {
    val basePrefix = config.baseUrl?.trimEnd('/')?.let { "$it/" } ?: ""

    fun pageUrl(offset: Int): String {
      val queryParts = mutableListOf<String>()
      for ((key, values) in parameters.entries()) {
        if (key == "_offset" || key == "_count") continue
        for (value in values) {
          queryParts.add("${key.encodeURLQueryComponent()}=${value.encodeURLQueryComponent()}")
        }
      }
      queryParts.add("_count=${parsed.count}")
      queryParts.add("_offset=$offset")
      return "$basePrefix${resourceType.name}?${queryParts.joinToString("&")}"
    }

    val links = mutableListOf<Bundle.Link>()
    links.add(
      Bundle.Link(relation = FhirString(value = "self"), url = Uri(value = pageUrl(parsed.offset))),
    )
    if (!parsed.summaryCountOnly && parsed.count > 0) {
      if (parsed.offset > 0) {
        val prevOffset = (parsed.offset - parsed.count).coerceAtLeast(0)
        links.add(
          Bundle.Link(
            relation = FhirString(value = "previous"),
            url = Uri(value = pageUrl(prevOffset)),
          ),
        )
      }
      if (parsed.offset + parsed.count < total) {
        val nextOffset = parsed.offset + parsed.count
        links.add(
          Bundle.Link(
            relation = FhirString(value = "next"),
            url = Uri(value = pageUrl(nextOffset)),
          ),
        )
      }
    }
    return links
  }
}
