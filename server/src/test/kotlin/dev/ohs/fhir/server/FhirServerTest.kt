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
import dev.ohs.fhir.engine.FhirEngineConfiguration
import dev.ohs.fhir.engine.FhirEngineProvider
import dev.ohs.fhir.engine.FhirEngineTestApi
import dev.ohs.fhir.model.r4.Base64Binary
import dev.ohs.fhir.model.r4.Binary
import dev.ohs.fhir.model.r4.Bundle
import dev.ohs.fhir.model.r4.CapabilityStatement
import dev.ohs.fhir.model.r4.Code
import dev.ohs.fhir.model.r4.Date
import dev.ohs.fhir.model.r4.Enumeration
import dev.ohs.fhir.model.r4.FhirDate
import dev.ohs.fhir.model.r4.HumanName
import dev.ohs.fhir.model.r4.OperationOutcome
import dev.ohs.fhir.model.r4.Patient
import dev.ohs.fhir.model.r4.String as FhirString
import dev.ohs.fhir.model.r4.Uri
import dev.ohs.fhir.model.r4.terminologies.AdministrativeGender
import dev.ohs.fhir.model.r4.terminologies.FHIRVersion
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.delete
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.io.encoding.Base64
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(FhirEngineTestApi::class)
class FhirServerTest {

  private lateinit var fhirEngine: FhirEngine

  @Before
  fun setUp() {
    FhirEngineProvider.cleanup()
    FhirEngineProvider.init(FhirEngineConfiguration(testMode = true))
    fhirEngine = FhirEngineProvider.getInstance()
  }

  @After
  fun tearDown() {
    FhirEngineProvider.cleanup()
  }

  private fun withFhirServer(
    config: FhirServerConfig = FhirServerConfig(baseUrl = "http://127.0.0.1:8080"),
    block: suspend ApplicationTestBuilder.() -> Unit,
  ) = testApplication {
    application { configureFhirServer(fhirEngine, config) }
    block()
  }

  @Test
  fun `GET metadata returns R4 CapabilityStatement and security headers`() = withFhirServer {
    val response = client.get("/metadata")

    response.status shouldBe HttpStatusCode.OK
    response.headers[HttpHeaders.ContentType] shouldContain "application/fhir+json"
    response.headers["X-Content-Type-Options"] shouldBe "nosniff"
    response.headers["X-Frame-Options"] shouldBe "DENY"
    response.headers["Cache-Control"] shouldBe "no-store"
    response.headers["Content-Security-Policy"] shouldBe
      "default-src 'none'; frame-ancestors 'none'"

    val cs = decodeResource(response.bodyAsText()) as CapabilityStatement
    cs.fhirVersion.value shouldBe FHIRVersion._4_0_1
    cs.rest.first().resource.first().readHistory?.value shouldBe false
  }

  @Test
  fun `supports full Patient CRUD lifecycle with ETag and If-Match`() = withFhirServer {
    val input =
      Patient(
        name =
          listOf(
            HumanName(
              family = FhirString(value = "Doe"),
              given = listOf(FhirString(value = "Jane")),
            ),
          ),
        gender = Enumeration(value = AdministrativeGender.Female),
      )

    // Create (POST)
    val createResp =
      client.post("/Patient") {
        contentType(FhirJsonContentType)
        setBody(encodeResource(input))
      }
    createResp.status shouldBe HttpStatusCode.Created
    createResp.headers[HttpHeaders.ETag] shouldBe "W/\"1\""
    val created = decodeResource(createResp.bodyAsText()) as Patient
    val id = created.id.shouldNotBeNull()
    createResp.headers[HttpHeaders.Location] shouldBe "http://127.0.0.1:8080/Patient/$id/_history/1"
    created.meta?.versionId?.value shouldBe "1"
    created.meta?.lastUpdated?.value.shouldNotBeNull()

    // Read (GET)
    val getResp = client.get("/Patient/$id")
    getResp.status shouldBe HttpStatusCode.OK
    getResp.headers[HttpHeaders.ETag] shouldBe "W/\"1\""
    val fetched = decodeResource(getResp.bodyAsText()) as Patient
    fetched.name.first().family?.value shouldBe "Doe"

    // Update with wrong If-Match -> 412 Precondition Failed
    val stalePut =
      client.put("/Patient/$id") {
        contentType(FhirJsonContentType)
        header(HttpHeaders.IfMatch, "W/\"999\"")
        setBody(encodeResource(fetched))
      }
    stalePut.status shouldBe HttpStatusCode.PreconditionFailed

    // Update with matching If-Match -> 200 OK, version 2
    val updatedInput =
      Patient(
        id = id,
        name = listOf(HumanName(family = FhirString(value = "Smith"))),
        gender = Enumeration(value = AdministrativeGender.Female),
      )
    val putResp =
      client.put("/Patient/$id") {
        contentType(FhirJsonContentType)
        header(HttpHeaders.IfMatch, "W/\"1\"")
        setBody(encodeResource(updatedInput))
      }
    putResp.status shouldBe HttpStatusCode.OK
    putResp.headers[HttpHeaders.ETag] shouldBe "W/\"2\""
    val updated = decodeResource(putResp.bodyAsText()) as Patient
    updated.name.first().family?.value shouldBe "Smith"
    updated.meta?.versionId?.value shouldBe "2"

    // Delete (DELETE)
    val deleteResp = client.delete("/Patient/$id") { header(HttpHeaders.IfMatch, "W/\"2\"") }
    deleteResp.status shouldBe HttpStatusCode.NoContent

    // Read after delete -> 404 OperationOutcome
    val missingResp = client.get("/Patient/$id")
    missingResp.status shouldBe HttpStatusCode.NotFound
    val outcome = decodeResource(missingResp.bodyAsText()) as OperationOutcome
    outcome.issue.first().code.value shouldBe OperationOutcome.IssueType.Not_Found
  }

  @Test
  fun `PUT upserts new resource when id does not exist`() = withFhirServer {
    val patient =
      Patient(id = "custom-p1", name = listOf(HumanName(family = FhirString(value = "Lin"))))

    val response =
      client.put("/Patient/custom-p1") {
        contentType(FhirJsonContentType)
        setBody(encodeResource(patient))
      }

    response.status shouldBe HttpStatusCode.Created
    response.headers[HttpHeaders.ETag] shouldBe "W/\"1\""
    val saved = decodeResource(response.bodyAsText()) as Patient
    saved.id shouldBe "custom-p1"
    saved.meta?.versionId?.value shouldBe "1"
  }

  @Test
  fun `PATCH applies RFC 6902 JSON Patch and validates media type`() = withFhirServer {
    val patient =
      Patient(
        id = "patch-p1",
        name = listOf(HumanName(family = FhirString(value = "OldName"))),
      )
    client.put("/Patient/patch-p1") {
      contentType(FhirJsonContentType)
      setBody(encodeResource(patient))
    }

    // Wrong media type -> 415
    val badMedia =
      client.patch("/Patient/patch-p1") {
        contentType(ContentType.Application.Json)
        setBody("""[{"op": "replace", "path": "/name/0/family", "value": "NewName"}]""")
      }
    badMedia.status shouldBe HttpStatusCode.UnsupportedMediaType

    // Valid JSON Patch -> 200 OK, version 2
    val patchResp =
      client.patch("/Patient/patch-p1") {
        contentType(JsonPatchContentType)
        header(HttpHeaders.IfMatch, "W/\"1\"")
        setBody("""[{"op": "replace", "path": "/name/0/family", "value": "NewName"}]""")
      }
    patchResp.status shouldBe HttpStatusCode.OK
    patchResp.headers[HttpHeaders.ETag] shouldBe "W/\"2\""
    val patched = decodeResource(patchResp.bodyAsText()) as Patient
    patched.name.first().family?.value shouldBe "NewName"
    patched.meta?.versionId?.value shouldBe "2"
  }

  @Test
  fun `search supports filters modifiers comparators sorting pagination and summary count`() =
    withFhirServer {
      val patients =
        listOf(
          Patient(
            id = "p1",
            name = listOf(HumanName(family = FhirString(value = "Adams"))),
            gender = Enumeration(value = AdministrativeGender.Female),
            birthDate = Date(value = FhirDate.fromString("1985-04-10")),
          ),
          Patient(
            id = "p2",
            name = listOf(HumanName(family = FhirString(value = "Brown"))),
            gender = Enumeration(value = AdministrativeGender.Male),
            birthDate = Date(value = FhirDate.fromString("1992-07-21")),
          ),
          Patient(
            id = "p3",
            name = listOf(HumanName(family = FhirString(value = "Clark"))),
            gender = Enumeration(value = AdministrativeGender.Female),
            birthDate = Date(value = FhirDate.fromString("2001-01-05")),
          ),
        )
      patients.forEach { p ->
        client.put("/Patient/${p.id}") {
          contentType(FhirJsonContentType)
          setBody(encodeResource(p))
        }
      }

      // Token + repeated date comparator range (AND)
      val filteredResp =
        client.get("/Patient?gender=female&birthdate=ge1980-01-01&birthdate=le1990-12-31")
      filteredResp.status shouldBe HttpStatusCode.OK
      val filtered = decodeResource(filteredResp.bodyAsText()) as Bundle
      filtered.total?.value shouldBe 1
      filtered.entry.map { (it.resource as Patient).id } shouldContainExactly listOf("p1")

      // String :exact modifier + comma OR
      val exactResp = client.get("/Patient?family:exact=Brown,Clark&_sort=-family")
      exactResp.status shouldBe HttpStatusCode.OK
      val exactBundle = decodeResource(exactResp.bodyAsText()) as Bundle
      exactBundle.total?.value shouldBe 2
      exactBundle.entry.map { (it.resource as Patient).id } shouldContainExactly listOf("p3", "p2")

      // Pagination (_count=2, _offset=0 -> has next, no previous)
      val page1Resp = client.get("/Patient?_sort=family&_count=2&_offset=0")
      val page1 = decodeResource(page1Resp.bodyAsText()) as Bundle
      page1.total?.value shouldBe 3
      page1.entry.map { (it.resource as Patient).id } shouldContainExactly listOf("p1", "p2")
      page1.link.map { it.relation.value } shouldContainExactly listOf("self", "next")

      // Page 2 (_count=2, _offset=2 -> has previous, no next)
      val page2Resp = client.get("/Patient?_sort=family&_count=2&_offset=2")
      val page2 = decodeResource(page2Resp.bodyAsText()) as Bundle
      page2.total?.value shouldBe 3
      page2.entry.map { (it.resource as Patient).id } shouldContainExactly listOf("p3")
      page2.link.map { it.relation.value } shouldContainExactly listOf("self", "previous")

      // _summary=count
      val countResp = client.get("/Patient?gender=female&_summary=count")
      val countBundle = decodeResource(countResp.bodyAsText()) as Bundle
      countBundle.total?.value shouldBe 2
      countBundle.entry shouldHaveSize 0

      // POST /{type}/_search
      val postSearchResp =
        client.submitForm(
          url = "/Patient/_search",
          formParameters = parameters { append("family:contains", "row") },
        )
      postSearchResp.status shouldBe HttpStatusCode.OK
      val postSearchBundle = decodeResource(postSearchResp.bodyAsText()) as Bundle
      postSearchBundle.entry.map { (it.resource as Patient).id } shouldContainExactly listOf("p2")
    }

  @Test
  fun `POST root processes transaction Bundle including Binary JSON Patch and rolls back on failure`() =
    withFhirServer {
      val patchOps = """[{"op": "replace", "path": "/name/0/family", "value": "Patched"}]"""
      val txBundle =
        Bundle(
          type = Enumeration(value = Bundle.BundleType.Transaction),
          entry =
            listOf(
              Bundle.Entry(
                resource =
                  Patient(
                    id = "tx-p1",
                    name = listOf(HumanName(family = FhirString(value = "Initial"))),
                  ),
                request =
                  Bundle.Entry.Request(
                    method = Enumeration(value = Bundle.HTTPVerb.Put),
                    url = Uri(value = "Patient/tx-p1"),
                  ),
              ),
              Bundle.Entry(
                resource =
                  Binary(
                    contentType = Code(value = "application/json-patch+json"),
                    data = Base64Binary(value = Base64.encode(patchOps.encodeToByteArray())),
                  ),
                request =
                  Bundle.Entry.Request(
                    method = Enumeration(value = Bundle.HTTPVerb.Patch),
                    url = Uri(value = "Patient/tx-p1"),
                    ifMatch = FhirString(value = "W/\"1\""),
                  ),
              ),
            ),
        )

      val txResp =
        client.post("/") {
          contentType(FhirJsonContentType)
          setBody(encodeResource(txBundle))
        }
      txResp.status shouldBe HttpStatusCode.OK
      val respBundle = decodeResource(txResp.bodyAsText()) as Bundle
      respBundle.type.value shouldBe Bundle.BundleType.Transaction_Response
      respBundle.entry shouldHaveSize 2
      respBundle.entry[0].response?.status?.value shouldBe "201 Created"
      respBundle.entry[0].response?.location?.value shouldBe
        "http://127.0.0.1:8080/Patient/tx-p1/_history/1"
      respBundle.entry[1].response?.status?.value shouldBe "200 OK"
      respBundle.entry[1].response?.etag?.value shouldBe "W/\"2\""

      val stored = decodeResource(client.get("/Patient/tx-p1").bodyAsText()) as Patient
      stored.name.first().family?.value shouldBe "Patched"

      // Failing transaction rolls back earlier writes
      val failingTx =
        Bundle(
          type = Enumeration(value = Bundle.BundleType.Transaction),
          entry =
            listOf(
              Bundle.Entry(
                resource = Patient(id = "tx-rollback"),
                request =
                  Bundle.Entry.Request(
                    method = Enumeration(value = Bundle.HTTPVerb.Put),
                    url = Uri(value = "Patient/tx-rollback"),
                  ),
              ),
              Bundle.Entry(
                resource = Patient(id = "tx-p1"),
                request =
                  Bundle.Entry.Request(
                    method = Enumeration(value = Bundle.HTTPVerb.Put),
                    url = Uri(value = "Patient/tx-p1"),
                    ifMatch = FhirString(value = "W/\"999\""),
                  ),
              ),
            ),
        )

      val failResp =
        client.post("/") {
          contentType(FhirJsonContentType)
          setBody(encodeResource(failingTx))
        }
      failResp.status shouldBe HttpStatusCode.PreconditionFailed
      client.get("/Patient/tx-rollback").status shouldBe HttpStatusCode.NotFound
    }

  @Test
  fun `POST root processes batch Bundle with isolated per-entry errors`() = withFhirServer {
    val batchBundle =
      Bundle(
        type = Enumeration(value = Bundle.BundleType.Batch),
        entry =
          listOf(
            Bundle.Entry(
              resource = Patient(id = "batch-ok"),
              request =
                Bundle.Entry.Request(
                  method = Enumeration(value = Bundle.HTTPVerb.Put),
                  url = Uri(value = "Patient/batch-ok"),
                ),
            ),
            Bundle.Entry(
              request =
                Bundle.Entry.Request(
                  method = Enumeration(value = Bundle.HTTPVerb.Get),
                  url = Uri(value = "Patient/does-not-exist"),
                ),
            ),
          ),
      )

    val resp =
      client.post("/") {
        contentType(FhirJsonContentType)
        setBody(encodeResource(batchBundle))
      }
    resp.status shouldBe HttpStatusCode.OK
    val respBundle = decodeResource(resp.bodyAsText()) as Bundle
    respBundle.type.value shouldBe Bundle.BundleType.Batch_Response
    respBundle.entry[0].response?.status?.value shouldBe "201 Created"
    respBundle.entry[1].response?.status?.value shouldBe "404 Not Found"
    (respBundle.entry[1].response?.outcome as OperationOutcome).issue.first().code.value shouldBe
      OperationOutcome.IssueType.Not_Found
  }

  @Test
  fun `rejects invalid resource types ids unknown search params and oversized payloads`() =
    withFhirServer(config = FhirServerConfig(maxRequestBodyBytes = 128)) {
      client.get("/NotAResource").status shouldBe HttpStatusCode.NotFound
      client.get("/Patient/bad\$id!").status shouldBe HttpStatusCode.BadRequest
      client.get("/Patient?nonexistentParam=foo").status shouldBe HttpStatusCode.BadRequest

      val tooLarge =
        client.post("/Patient") {
          contentType(FhirJsonContentType)
          setBody("{\"resourceType\":\"Patient\",\"id\":\"p\",\"padding\":\"${"x".repeat(256)}\"}")
        }
      tooLarge.status shouldBe HttpStatusCode.PayloadTooLarge
    }
}
