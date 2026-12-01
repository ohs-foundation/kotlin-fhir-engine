/*
 * Copyright 2023-2026 Open Health Stack Foundation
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

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import dev.ohs.fhir.engine.NetworkConfiguration
import dev.ohs.fhir.model.r4.Bundle
import dev.ohs.fhir.model.r4.Condition
import dev.ohs.fhir.model.r4.Enumeration
import dev.ohs.fhir.model.r4.HumanName
import dev.ohs.fhir.model.r4.OperationOutcome
import dev.ohs.fhir.model.r4.Patient
import dev.ohs.fhir.model.r4.Resource
import dev.ohs.fhir.model.r4.String as FhirR4String
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondOk
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.util.GZipEncoder
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.toByteArray
import kotlin.test.Ignore
import kotlin.test.Test
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray

class KtorHttpServiceTest {

  private val parser = Json

  @Test // https://github.com/google/android-fhir/issues/1892
  fun should_assemble_download_request_correctly() = runTest {
    // checks that a download request can be made successfully with parameters without exception
    var requestHeaders: Headers? = null
    val httpService =
      KtorHttpService.Builder("/", NetworkConfiguration())
        .build(
          engine =
            MockEngine { request ->
              requestHeaders = request.headers
              respondOk(
                parser.encodeToString(
                  Patient(
                    id = "patient-001",
                    name =
                      listOf(
                        HumanName(
                          given = listOf(FhirR4String(value = "John")),
                          family = FhirR4String(value = "Doe"),
                        ),
                      ),
                  ),
                ),
              )
            },
        )

    val result =
      httpService.get("Patient/patient-001", mapOf("If-Match" to "randomResourceVersionID"))
    requestHeaders!!["If-Match"] shouldBe "randomResourceVersionID"
    // No exception should occur
    result.shouldBeInstanceOf<Patient>()
  }

  @Test // https://github.com/google/android-fhir/issues/1892
  fun should_assemble_upload_bundle_request_correctly() = runTest {
    // checks that a upload request can be made successfully with parameters without exception
    var requestHeaders: Headers? = null
    val httpService =
      KtorHttpService.Builder("/", NetworkConfiguration())
        .build(
          engine =
            MockEngine { request ->
              requestHeaders = request.headers
              respondOk(
                parser.encodeToString(
                  Bundle(
                    id = "transaction-response-1",
                    type = Enumeration(value = Bundle.BundleType.Transaction_Response),
                  ),
                ),
              )
            },
        )
    val request =
      Bundle(id = "transaction-1", type = Enumeration(value = Bundle.BundleType.Transaction))

    val result = httpService.post("", request, mapOf("If-Match" to "randomResourceVersionID"))
    requestHeaders!!["If-Match"] shouldBe "randomResourceVersionID"
    // No exception has occurred
    result.shouldBeInstanceOf<Bundle>()
  }

  @Test // https://github.com/ohs-foundation/kotlin-fhir-engine/issues/83
  fun should_post_bundle_to_base_url_without_appending_dot_segment() = runTest {
    var requestData: HttpRequestData? = null
    val httpService =
      KtorHttpService.Builder("https://example.com/fhir/", NetworkConfiguration())
        .build(
          engine =
            MockEngine { request ->
              requestData = request
              respondOk(
                parser.encodeToString(
                  Bundle(
                    id = "transaction-response-1",
                    type = Enumeration(value = Bundle.BundleType.Transaction_Response),
                  ),
                ),
              )
            },
        )
    val request =
      Bundle(id = "transaction-1", type = Enumeration(value = Bundle.BundleType.Transaction))

    httpService.post("", request, emptyMap())

    requestData!!.url.encodedPath.shouldBeEqual("/fhir/")
  }

  @Test
  fun get_validResponse_keepsDateTimesAndNarratives() = runTest {
    val json =
      """{"resourceType":"Condition","id":"c1","subject":{"reference":"Patient/p1"},"recordedDate":"2020-01-01T10:20:30Z","text":{"status":"generated","div":"<div xmlns=\"http://www.w3.org/1999/xhtml\">Flu</div>"}}"""

    val condition = respondingWith(json).get("Condition/c1", emptyMap()) as Condition

    condition.recordedDate?.value.toString() shouldBe "2020-01-01T10:20:30Z"
    condition.text?.div?.value shouldContain "Flu"
  }

  @Test
  fun get_invalidResponse_isRepaired() = runTest {
    val json =
      """{"resourceType":"Patient","id":"p1","birthDate":"2000-01-02T10:00:00Z","text":{"div":"<div xmlns=\"http://www.w3.org/1999/xhtml\">Hi</div>"}}"""

    val patient = respondingWith(json).get("Patient/p1", emptyMap()) as Patient

    patient.birthDate?.value.toString() shouldBe "2000-01-02"
    patient.text shouldBe null
  }

  @Test
  fun get_birthDateWithTime_isRepaired() = runTest {
    val json = """{"resourceType":"Patient","id":"p1","birthDate":"2000-01-02T10:00:00Z"}"""

    val patient = respondingWith(json).get("Patient/p1", emptyMap()) as Patient

    patient.birthDate?.value.toString() shouldBe "2000-01-02"
  }

  @Test
  fun get_unrepairableResponse_throwsTheFirstError() = runTest {
    val json =
      """{"resourceType":"Patient","id":"p1","gender":"invalid","birthDate":"2000-01-02T10:00:00Z"}"""
    val firstError = shouldThrow<Exception> { parser.decodeFromString<Resource>(json) }

    val thrown = shouldThrow<Exception> { respondingWith(json).get("Patient/p1", emptyMap()) }

    thrown.message shouldBe firstError.message
    thrown.suppressedExceptions.size shouldBe 1
  }

  @Test
  fun get_invalidResponse_logsWhatWasRepaired() = runTest {
    val json =
      """{"resourceType":"Patient","id":"p1","birthDate":"2000-01-02T10:00:00Z","contained":[{"resourceType":"Condition","id":"c1","subject":{"reference":"#"},"recordedDate":"2020-01-01T10:20:30Z","text":{"div":"<div xmlns=\"http://www.w3.org/1999/xhtml\">Flu</div>"}}]}"""
    val warnings = mutableListOf<String>()
    val writer =
      object : LogWriter() {
        override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
          if (severity == Severity.Warn) warnings.add(message)
        }
      }
    Logger.addLogWriter(writer)
    try {
      respondingWith(json).get("Patient/p1", emptyMap())
    } finally {
      Logger.setLogWriters(Logger.config.logWriterList - writer)
    }

    warnings shouldBe
      listOf(
        "Repaired Condition/c1 from the server, which failed to parse. Removed text",
        "Repaired Patient/p1 from the server, which failed to parse. Cut the time off birthDate",
      )
  }

  @Test
  fun get_bundleInsideABundle_repairsOnlyTheInvalidResource() = runTest {
    fun condition(id: String, text: String) =
      """{"resource":{"resourceType":"Condition","id":"$id","subject":{"reference":"Patient/p1"},"recordedDate":"2020-01-01T10:20:30Z","text":$text}}"""
    val valid =
      """{"status":"generated","div":"<div xmlns=\"http://www.w3.org/1999/xhtml\">Flu</div>"}"""
    val noStatus = """{"div":"<div xmlns=\"http://www.w3.org/1999/xhtml\">Flu</div>"}"""
    val inner =
      """{"resourceType":"Bundle","id":"inner","type":"collection","entry":[${condition("c1", valid)},${condition("c2", noStatus)}]}"""
    val json = """{"resourceType":"Bundle","type":"searchset","entry":[{"resource":$inner}]}"""

    val bundle = respondingWith(json).get("Bundle", emptyMap()) as Bundle
    val conditions =
      (bundle.entry.single().resource as Bundle).entry.map { it.resource as Condition }

    conditions.map { it.recordedDate?.value.toString() } shouldBe
      listOf("2020-01-01T10:20:30Z", "2020-01-01T10:20:30Z")
    conditions.map { it.text != null } shouldBe listOf(true, false)
  }

  @Test
  fun get_bundleWithInvalidResponseOutcome_isRepaired() = runTest {
    val json =
      """{"resourceType":"Bundle","type":"transaction-response","entry":[{"response":{"status":"201 Created","outcome":{"resourceType":"OperationOutcome","text":{"div":"<div xmlns=\"http://www.w3.org/1999/xhtml\">Created</div>"},"issue":[{"severity":"information","code":"informational"}]}}}]}"""

    val bundle = respondingWith(json).get("", emptyMap()) as Bundle

    val outcome = bundle.entry.single().response?.outcome as OperationOutcome
    outcome.text shouldBe null
    outcome.issue.size shouldBe 1
  }

  @Test
  fun get_bundleWithOneInvalidEntry_repairsOnlyThatEntry() = runTest {
    fun condition(id: String, text: String) =
      """{"resource":{"resourceType":"Condition","id":"$id","subject":{"reference":"Patient/p1"},"recordedDate":"2020-01-01T10:20:30Z","text":$text}}"""
    val valid =
      """{"status":"generated","div":"<div xmlns=\"http://www.w3.org/1999/xhtml\">Flu</div>"}"""
    val noStatus = """{"div":"<div xmlns=\"http://www.w3.org/1999/xhtml\">Flu</div>"}"""
    val json =
      """{"resourceType":"Bundle","type":"searchset","entry":[""" +
        listOf(condition("c1", valid), condition("c2", noStatus), condition("c3", valid))
          .joinToString(",") +
        "]}"

    val bundle = respondingWith(json).get("Condition", emptyMap()) as Bundle
    val conditions = bundle.entry.map { it.resource as Condition }

    conditions.map { it.recordedDate?.value.toString() } shouldBe
      listOf("2020-01-01T10:20:30Z", "2020-01-01T10:20:30Z", "2020-01-01T10:20:30Z")
    conditions.map { it.text != null } shouldBe listOf(true, false, true)
  }

  @Test
  fun get_invalidResponse_keepsItsValidDateTimesAndNarratives() = runTest {
    val narrative =
      """{"status":"generated","div":"<div xmlns=\"http://www.w3.org/1999/xhtml\">Hi</div>"}"""
    val json =
      """{"resourceType":"Patient","id":"p1","text":$narrative,"birthDate":"2000-01-02T10:00:00Z","contained":[{"resourceType":"Condition","id":"c1","subject":{"reference":"#"},"recordedDate":"2020-01-01T10:20:30Z"}]}"""

    val patient = respondingWith(json).get("Patient/p1", emptyMap()) as Patient

    patient.birthDate?.value.toString() shouldBe "2000-01-02"
    patient.text?.div?.value shouldContain "Hi"
    (patient.contained.single() as Condition).recordedDate?.value.toString() shouldBe
      "2020-01-01T10:20:30Z"
  }

  // Ktor's DefaultRequest drops the base URL path when it has no trailing slash, so the request
  // goes to /Patient. Enable once the base URL keeps its path.
  @Ignore
  @Test
  fun should_keep_base_url_path_without_trailing_slash() = runTest {
    var requestData: HttpRequestData? = null
    val httpService =
      KtorHttpService.Builder("https://hapi.fhir.org/baseR4", NetworkConfiguration())
        .build(
          engine =
            MockEngine { request ->
              requestData = request
              respondOk(parser.encodeToString(Patient(id = "patient-001")))
            },
        )

    httpService.get("Patient/patient-001", emptyMap())

    requestData!!.url.encodedPath.shouldBeEqual("/baseR4/Patient/patient-001")
  }

  @Test
  fun should_use_fhir_converter_to_serialize_and_deserialize_request_and_response_for_fhir_resources() =
    runTest {
      val httpService =
        KtorHttpService.Builder("/", NetworkConfiguration())
          .build(
            engine =
              MockEngine { request ->
                respondOk(
                  parser.encodeToString(
                    Bundle(
                      id = "transaction-response-1",
                      type = Enumeration(value = Bundle.BundleType.Transaction_Response),
                    ),
                  ),
                )
              },
          )
      val request =
        Bundle(id = "transaction-1", type = Enumeration(value = Bundle.BundleType.Transaction))

      val result = httpService.post("", request, emptyMap())

      result.shouldBeInstanceOf<Bundle>()
      result.type.value.shouldBe(Bundle.BundleType.Transaction_Response)
      result.id.shouldBe("transaction-response-1")
    }

  @Test
  fun should_gzip_upload_body_when_uploadWithGzip_enabled() = runTest {
    var sentBody: ByteArray? = null
    var sentContentEncoding: String? = null
    val httpService =
      KtorHttpService.Builder("/", NetworkConfiguration(uploadWithGzip = true))
        .build(
          engine =
            MockEngine { request ->
              sentBody = request.body.toByteArray()
              sentContentEncoding =
                request.body.headers[HttpHeaders.ContentEncoding]
                  ?: request.headers[HttpHeaders.ContentEncoding]
              respondOk(
                parser.encodeToString(
                  Bundle(
                    id = "transaction-response-1",
                    type = Enumeration(value = Bundle.BundleType.Transaction_Response),
                  ),
                ),
              )
            },
        )
    val request =
      Bundle(id = "transaction-1", type = Enumeration(value = Bundle.BundleType.Transaction))

    httpService.post("", request, emptyMap())

    val body = sentBody!!
    if (supportsRequestCompression()) {
      sentContentEncoding.shouldBe("gzip")
      body[0].shouldBe(0x1f.toByte())
      body[1].shouldBe(0x8b.toByte())
      gunzip(body).shouldBe(parser.encodeToString<Resource>(request))
    } else {
      sentContentEncoding.shouldBe(null)
      body.decodeToString().startsWith("{").shouldBe(true)
    }
  }

  @Test
  fun should_not_gzip_upload_body_by_default() = runTest {
    var sentBody: ByteArray? = null
    var sentContentEncoding: String? = null
    val httpService =
      KtorHttpService.Builder("/", NetworkConfiguration())
        .build(
          engine =
            MockEngine { request ->
              sentBody = request.body.toByteArray()
              sentContentEncoding =
                request.body.headers[HttpHeaders.ContentEncoding]
                  ?: request.headers[HttpHeaders.ContentEncoding]
              respondOk(
                parser.encodeToString(
                  Bundle(
                    id = "transaction-response-1",
                    type = Enumeration(value = Bundle.BundleType.Transaction_Response),
                  ),
                ),
              )
            },
        )
    val request =
      Bundle(id = "transaction-1", type = Enumeration(value = Bundle.BundleType.Transaction))

    httpService.post("", request, emptyMap())

    sentContentEncoding.shouldBe(null)
    sentBody!!.decodeToString().startsWith("{").shouldBe(true)
  }

  @Test
  fun gzippedUpload_setsContentLength() = runTest {
    if (!supportsRequestCompression()) return@runTest
    var sent: HttpRequestData? = null
    var sentBody: ByteArray? = null
    gzipHttpService { request ->
        sent = request
        sentBody = request.body.toByteArray()
      }
      .post("", Patient(id = "patient-1"), emptyMap())

    sent!!.body.contentLength.shouldBe(sentBody!!.size.toLong())
    sent!!.body.contentType.shouldBe(ContentType.Application.Json)
  }

  @Test
  fun gzippedPatch_keepsJsonPatchContentType() = runTest {
    if (!supportsRequestCompression()) return@runTest
    var sent: HttpRequestData? = null
    gzipHttpService { sent = it }.patch("Patient/patient-1", JsonArray(emptyList()), emptyMap())

    sent!!.body.contentType.toString().shouldContain("application/json-patch+json")
  }

  @Test
  fun gzipEnabled_decompressesGzippedResponse() = runTest {
    if (!supportsRequestCompression()) return@runTest
    val gzippedPatient =
      gzip(parser.encodeToString<Resource>(Patient(id = "patient-1")).encodeToByteArray())
    val httpService =
      KtorHttpService.Builder("/", NetworkConfiguration(uploadWithGzip = true))
        .build(
          engine =
            MockEngine {
              respond(
                ByteReadChannel(gzippedPatient),
                headers = headersOf(HttpHeaders.ContentEncoding, "gzip"),
              )
            },
        )

    httpService.get("Patient/patient-1", emptyMap()).id.shouldBe("patient-1")
  }

  @Test
  fun gzippedUpload_appendsGzipToAnExistingContentEncoding() = runTest {
    if (!supportsRequestCompression()) return@runTest
    var sent: HttpRequestData? = null
    gzipHttpService { sent = it }
      .post("", Patient(id = "patient-1"), mapOf(HttpHeaders.ContentEncoding to "deflate"))

    sent!!.headers.getAll(HttpHeaders.ContentEncoding).shouldBe(listOf("deflate", "gzip"))
  }

  @Test
  fun gzipEnabled_requestWithoutBody_isNotGzipped() = runTest {
    var sent: HttpRequestData? = null
    gzipHttpService { sent = it }
      .get("Patient/patient-1", mapOf(HttpHeaders.ContentEncoding to "deflate"))

    sent!!.headers.getAll(HttpHeaders.ContentEncoding).orEmpty().shouldNotContain("gzip")
  }

  private suspend fun gunzip(bytes: ByteArray) =
    GZipEncoder.decode(ByteReadChannel(bytes)).toByteArray().decodeToString()

  /** A service with gzip uploads on, passing each request to [onRequest]. */
  private fun gzipHttpService(onRequest: suspend (HttpRequestData) -> Unit) =
    KtorHttpService.Builder("/", NetworkConfiguration(uploadWithGzip = true))
      .build(
        engine =
          MockEngine { request ->
            onRequest(request)
            respondOk(parser.encodeToString(Patient(id = "patient-1")))
          },
      )

  private fun respondingWith(json: String) =
    KtorHttpService.Builder("/", NetworkConfiguration())
      .build(engine = MockEngine { respondOk(json) })
}
