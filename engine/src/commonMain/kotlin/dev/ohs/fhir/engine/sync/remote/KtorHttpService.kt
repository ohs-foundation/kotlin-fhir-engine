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
package dev.ohs.fhir.engine.sync.remote

import co.touchlab.kermit.Logger as KermitLogger
import dev.ohs.fhir.engine.NetworkConfiguration
import dev.ohs.fhir.engine.sync.HttpAuthenticator
import dev.ohs.fhir.model.r4.Resource
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.cache.HttpCache
import io.ktor.client.plugins.compression.ContentEncoding
import io.ktor.client.plugins.compression.ContentEncodingConfig
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.headers
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Ktor implementation of the [FhirHttpService]. */
internal class KtorHttpService(
  private val client: HttpClient,
  private val fhirJson: Json = Json,
  compressUploads: Boolean = false,
) : FhirHttpService {

  private val compressUploads: Boolean

  init {
    if (compressUploads && !supportsRequestCompression()) {
      KermitLogger.w {
        "uploadWithGzip is not supported on this platform. Uploads are sent uncompressed."
      }
    }
    this.compressUploads = compressUploads && supportsRequestCompression()
  }

  /** Closes the [HttpClient]. Every later request on this service fails. */
  override fun close() {
    client.close()
  }

  /**
   * Parses a response, and only when that fails retries with [repair]. When the retry fails too,
   * the first error is thrown, since it describes the response the server sent.
   */
  private fun decode(json: String): Resource =
    try {
      fhirJson.decodeFromString<Resource>(json)
    } catch (original: Exception) {
      try {
        fhirJson.decodeFromString<Resource>(repair(json))
      } catch (retry: Exception) {
        original.addSuppressed(retry)
        throw original
      }
    }

  /** Repairs a response that failed to parse. JSON that can't be read at all is left as it is. */
  private fun repair(json: String): String {
    val root = runCatching { lenientJson.parseToJsonElement(json) }.getOrNull() ?: return json
    return encode(repairResource(root))
  }

  /**
   * Repairs the invalid values kotlin-fhir rejects in [resource], and leaves the valid ones alone.
   *
   * Resources nested in it, such as bundle entries and contained resources, are repaired first and
   * on their own, by [repairNestedResources]. So one invalid entry leaves the rest of a bundle as
   * the server sent it, and the parses below are of the smallest resource that holds the problem.
   *
   * kotlin-fhir's errors don't say which field failed. So every candidate from [findRepairs] is
   * applied first, then each one is undone on its own, and stays undone when the resource still
   * parses without it. That costs one parse per candidate, paid only by a resource that failed.
   *
   * The repairs that are kept are logged, since the stored resource then differs from the server's.
   */
  private fun repairResource(original: JsonElement): JsonElement {
    val resource = repairNestedResources(original)
    if (resource != original && parses(resource)) return resource
    val needed = findRepairs(resource, emptyList()).toMutableMap()
    val allApplied = applyRepairs(resource, emptyList(), needed)
    if (needed.isEmpty() || !parses(allApplied)) return allApplied
    for (path in needed.keys.toList()) {
      val withoutThisOne = needed.filterKeys { it != path }
      if (parses(applyRepairs(resource, emptyList(), withoutThisOne))) needed.remove(path)
    }
    KermitLogger.w {
      "Repaired ${describe(resource)} from the server, which failed to parse. " +
        needed.entries.joinToString("; ") { (path, repair) ->
          val field = formatPath(path)
          if (repair == null) "Removed $field" else "Cut the time off $field"
        }
    }
    return applyRepairs(resource, emptyList(), needed)
  }

  /** Repairs each resource nested in [element] that fails to parse on its own. */
  private fun repairNestedResources(element: JsonElement): JsonElement {
    fun repairChild(child: JsonElement): JsonElement =
      when {
        !isResource(child) -> repairNestedResources(child)
        parses(child) -> child
        else -> repairResource(child)
      }
    return when (element) {
      is JsonObject -> JsonObject(element.mapValues { (_, value) -> repairChild(value) })
      is JsonArray -> JsonArray(element.map { repairChild(it) })
      else -> element
    }
  }

  private fun isResource(element: JsonElement): Boolean =
    element is JsonObject && element["resourceType"] is JsonPrimitive

  /** The resource as `Patient/p1`, or as much of that as it has. Values aren't logged. */
  private fun describe(resource: JsonElement): String {
    val fields = resource as? JsonObject
    val type = (fields?.get("resourceType") as? JsonPrimitive)?.content ?: "a resource"
    val id = (fields?.get("id") as? JsonPrimitive)?.content
    return if (id == null) type else "$type/$id"
  }

  /** A path such as `name[0].text`. */
  private fun formatPath(path: List<Any>): String =
    path.joinToString("") { if (it is Int) "[$it]" else ".$it" }.removePrefix(".")

  private fun parses(resource: JsonElement): Boolean =
    runCatching { fhirJson.decodeFromString<Resource>(encode(resource)) }.isSuccess

  private fun encode(element: JsonElement): String =
    lenientJson.encodeToString(JsonElement.serializer(), element)

  /**
   * Finds the values that may be what kotlin-fhir rejects, keyed by their path in [element].
   * Resources nested in [element] are skipped, since [repairNestedResources] has repaired them.
   * 1. A dateTime in a field ending in `Date`, such as a birthDate with a time. The repair is the
   *    date alone.
   * 2. A narrative, which fails to parse when its status is missing. The repair is `null`, which
   *    removes it.
   */
  private fun findRepairs(element: JsonElement, path: List<Any>): Map<List<Any>, JsonElement?> =
    when (element) {
      is JsonObject ->
        buildMap {
          for ((key, value) in element) {
            val valuePath = path + key
            when {
              key == "text" && looksLikeNarrative(value) -> put(valuePath, null)
              key.endsWith("Date") && looksLikeDateTime(value) ->
                put(valuePath, JsonPrimitive((value as JsonPrimitive).content.take(DATE_LENGTH)))
              !isResource(value) -> putAll(findRepairs(value, valuePath))
            }
          }
        }
      is JsonArray ->
        buildMap {
          element.forEachIndexed { i, value ->
            if (!isResource(value)) putAll(findRepairs(value, path + i))
          }
        }
      else -> emptyMap()
    }

  private fun applyRepairs(
    element: JsonElement,
    path: List<Any>,
    repairs: Map<List<Any>, JsonElement?>,
  ): JsonElement =
    when (element) {
      is JsonObject ->
        JsonObject(
          buildMap {
            for ((key, value) in element) {
              val valuePath = path + key
              if (valuePath in repairs) {
                repairs[valuePath]?.let { put(key, it) }
              } else {
                put(key, applyRepairs(value, valuePath, repairs))
              }
            }
          },
        )
      is JsonArray ->
        JsonArray(element.mapIndexed { i, value -> applyRepairs(value, path + i, repairs) })
      else -> element
    }

  private fun looksLikeNarrative(element: JsonElement?): Boolean =
    element is JsonObject && element.containsKey("div")

  private fun looksLikeDateTime(element: JsonElement): Boolean =
    element is JsonPrimitive && element.isString && dateTimeRegex.matches(element.content)

  override suspend fun get(path: String, headers: Map<String, String>): Resource {
    val json: String =
      client.get(path) { headers { headers.forEach { (k, v) -> append(k, v) } } }.body()
    return decode(json)
  }

  override suspend fun post(
    path: String,
    resource: Resource,
    headers: Map<String, String>,
  ): Resource {
    val body = uploadBody(ContentType.Application.Json) { fhirJson.encodeToString(resource) }
    val json: String =
      client
        .post(path) {
          headers { headers.forEach { (k, v) -> append(k, v) } }
          setUploadBody(body)
        }
        .body()
    return decode(json)
  }

  override suspend fun put(
    path: String,
    resource: Resource,
    headers: Map<String, String>,
  ): Resource {
    val body = uploadBody(ContentType.Application.Json) { fhirJson.encodeToString(resource) }
    val json: String =
      client
        .put(path) {
          headers { headers.forEach { (k, v) -> append(k, v) } }
          setUploadBody(body)
        }
        .body()
    return decode(json)
  }

  override suspend fun patch(
    path: String,
    patchDocument: JsonArray,
    headers: Map<String, String>,
  ): Resource {
    val body =
      uploadBody(ContentType.parse("application/json-patch+json")) { patchDocument.toString() }
    val json: String =
      client
        .patch(path) {
          headers { headers.forEach { (k, v) -> append(k, v) } }
          setUploadBody(body)
        }
        .body()
    return decode(json)
  }

  /**
   * Encodes the upload body, gzipped when [compressUploads] is on, off the caller's thread so a
   * large bundle doesn't block it. android-fhir does both on OkHttp's threads. The gzipped bytes
   * are sent whole, so the request carries a Content-Length, as android-fhir's
   * GzipUploadInterceptor does. Servers that reject chunked uploads need it.
   */
  private suspend fun uploadBody(contentType: ContentType, encode: () -> String): OutgoingContent =
    withContext(Dispatchers.Default) {
      val body = encode()
      if (compressUploads) {
        ByteArrayContent(gzip(body.encodeToByteArray()), contentType)
      } else {
        TextContent(body, contentType)
      }
    }

  private fun HttpRequestBuilder.setUploadBody(body: OutgoingContent) {
    if (compressUploads) header(HttpHeaders.ContentEncoding, "gzip")
    setBody(body)
  }

  override suspend fun delete(path: String, headers: Map<String, String>): Resource {
    val json: String =
      client.delete(path) { headers { headers.forEach { (k, v) -> append(k, v) } } }.body()
    return decode(json)
  }

  companion object {
    private val lenientJson = Json {
      ignoreUnknownKeys = true
      isLenient = true
    }

    /** A date followed by a time, such as `2000-01-02T10:00:00Z`. */
    private val dateTimeRegex = Regex("""\d{4}-\d{2}-\d{2}T.*""")

    /** The length of the date at the start of a dateTime, `yyyy-MM-dd`. */
    private const val DATE_LENGTH = 10

    fun builder(baseUrl: String, networkConfiguration: NetworkConfiguration) =
      Builder(baseUrl, networkConfiguration)
  }

  class Builder(
    private val baseUrl: String,
    private val networkConfiguration: NetworkConfiguration,
  ) {
    private var authenticator: HttpAuthenticator? = null
    private var httpLogger: HttpLogger? = null

    private fun HttpClientConfig<*>.configureClient() {
      expectSuccess = true
      install(HttpTimeout) {
        connectTimeoutMillis = networkConfiguration.connectionTimeOut * 1000
        requestTimeoutMillis = networkConfiguration.readTimeOut * 1000
        socketTimeoutMillis = networkConfiguration.writeTimeOut * 1000
      }

      // Uploads are gzipped in setUploadBody. The plugin only decompresses gzipped responses.
      if (networkConfiguration.uploadWithGzip && supportsRequestCompression()) {
        install(ContentEncoding) {
          gzip()
          mode = ContentEncodingConfig.Mode.DecompressResponse
        }
      }

      if (networkConfiguration.httpCache != null) {
        install(HttpCache)
      }

      install(DefaultRequest) {
        url(baseUrl)
        authenticator?.let {
          headers {
            val authMethod = it.getAuthenticationMethod()
            append(HttpHeaders.Authorization, authMethod.getAuthorizationHeader())
          }
        }
      }

      httpLogger?.let { loggerConfig ->
        install(Logging) {
          level =
            when (loggerConfig.level) {
              HttpLogger.Level.NONE -> LogLevel.NONE
              HttpLogger.Level.BASIC -> LogLevel.INFO
              HttpLogger.Level.HEADERS -> LogLevel.HEADERS
              HttpLogger.Level.BODY -> LogLevel.ALL
            }
          logger =
            object : io.ktor.client.plugins.logging.Logger {
              override fun log(message: String) {
                KermitLogger.v { message }
              }
            }
          sanitizeHeader { header -> loggerConfig.headersToIgnore.contains(header) }
        }
      }
    }

    fun setAuthenticator(authenticator: HttpAuthenticator?) = apply {
      this.authenticator = authenticator
    }

    fun setHttpLogger(httpLogger: HttpLogger) = apply { this.httpLogger = httpLogger }

    internal fun build(engine: HttpClientEngine): KtorHttpService {
      val client = HttpClient(engine) { configureClient() }
      return KtorHttpService(client, compressUploads = networkConfiguration.uploadWithGzip)
    }

    fun build(): KtorHttpService {
      val client = HttpClient { configureClient() }
      return KtorHttpService(client, compressUploads = networkConfiguration.uploadWithGzip)
    }
  }
}
