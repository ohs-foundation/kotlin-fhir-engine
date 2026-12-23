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
package dev.ohs.fhir.engine.sync.download

import dev.ohs.fhir.engine.sync.SyncDataParams
import dev.ohs.fhir.engine.toTimeZoneString
import dev.ohs.fhir.model.r4.Binary
import dev.ohs.fhir.model.r4.Bundle
import dev.ohs.fhir.model.r4.Code
import dev.ohs.fhir.model.r4.CodeableConcept
import dev.ohs.fhir.model.r4.Enumeration
import dev.ohs.fhir.model.r4.FhirDateTime
import dev.ohs.fhir.model.r4.Instant as FhirInstant
import dev.ohs.fhir.model.r4.Meta
import dev.ohs.fhir.model.r4.Observation
import dev.ohs.fhir.model.r4.OperationOutcome
import dev.ohs.fhir.model.r4.Patient
import dev.ohs.fhir.model.r4.Resource
import dev.ohs.fhir.model.r4.Uri
import dev.ohs.fhir.model.r4.terminologies.ResourceType
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Instant
import kotlin.to
import kotlinx.coroutines.test.runTest

class ResourceParamsBasedDownloadWorkManagerTest {

  @Test
  fun getNextRequestUrl_shouldReturnNextResourceUrls() = runTest {
    val downloadManager =
      ResourceParamsBasedDownloadWorkManager(
        mapOf(
          ResourceType.Patient to mapOf("address-city" to "NAIROBI"),
          ResourceType.Immunization to emptyMap(),
          ResourceType.Observation to emptyMap(),
        ),
        TestResourceParamsBasedDownloadWorkManagerContext("2022-03-20"),
      )

    val urlsToDownload = mutableListOf<String>()
    do {
      val url = downloadManager.getNextRequest()?.let { (it as UrlDownloadRequest).url }
      if (url != null) {
        urlsToDownload.add(url)
      }
    } while (url != null)

    urlsToDownload shouldContainExactlyInAnyOrder
      listOf(
        "Patient?address-city=NAIROBI&_sort=_lastUpdated&_lastUpdated=gt2022-03-20",
        "Observation?_sort=_lastUpdated&_lastUpdated=gt2022-03-20",
        "Immunization?_sort=_lastUpdated&_lastUpdated=gt2022-03-20",
      )
  }

  @Test
  fun getNextRequestUrl_shouldReturnResourceAndPageUrlsAsNextUrls() = runTest {
    val downloadManager =
      ResourceParamsBasedDownloadWorkManager(
        mapOf(ResourceType.Patient to emptyMap(), ResourceType.Observation to emptyMap()),
        TestResourceParamsBasedDownloadWorkManagerContext("2022-03-20"),
      )

    val urlsToDownload = mutableListOf<String>()
    do {
      val url = downloadManager.getNextRequest()?.let { (it as UrlDownloadRequest).url }
      if (url != null) {
        urlsToDownload.add(url)
      }
      // Call process response so that It can add the next page url to be downloaded next.
      when (url) {
        "Patient?_sort=_lastUpdated&_lastUpdated=gt2022-03-20",
        "Observation?_sort=_lastUpdated&_lastUpdated=gt2022-03-20", -> {
          downloadManager.processResponse(
            Bundle(
              type = Enumeration(value = Bundle.BundleType.Searchset),
              link =
                listOf(
                  Bundle.Link(
                    url = Uri(value = "http://url-to-next-page?token=pageToken"),
                    relation = dev.ohs.fhir.model.r4.String(value = "next"),
                  ),
                ),
            ),
          )
        }
      }
    } while (url != null)

    urlsToDownload shouldContainExactlyInAnyOrder
      listOf(
        "Patient?_sort=_lastUpdated&_lastUpdated=gt2022-03-20",
        "http://url-to-next-page?token=pageToken",
        "Observation?_sort=_lastUpdated&_lastUpdated=gt2022-03-20",
        "http://url-to-next-page?token=pageToken",
      )
  }

  @Test
  fun getNextRequestUrl_withLastUpdatedTimeProvidedInContext_ShouldAppendGtPrefixToLastUpdatedSearchParam() =
    runTest {
      val downloadManager =
        ResourceParamsBasedDownloadWorkManager(
          mapOf(ResourceType.Patient to emptyMap()),
          TestResourceParamsBasedDownloadWorkManagerContext("2022-06-28"),
        )
      val url = downloadManager.getNextRequest()?.let { (it as UrlDownloadRequest).url }
      url shouldBe ("Patient?_sort=_lastUpdated&_lastUpdated=gt2022-06-28")
    }

  @Test
  fun getNextRequestUrl_withLastUpdatedSyncParamProvided_shouldReturnUrlWithExactProvidedLastUpdatedSyncParam() =
    runTest {
      val downloadManager =
        ResourceParamsBasedDownloadWorkManager(
          mapOf(
            ResourceType.Patient to
              mapOf(
                SyncDataParams.LAST_UPDATED_KEY to "2022-06-28",
                SyncDataParams.SORT_KEY to "status",
              ),
          ),
          TestResourceParamsBasedDownloadWorkManagerContext("2022-07-07"),
        )
      val url = downloadManager.getNextRequest()?.let { (it as UrlDownloadRequest).url }
      url shouldBe "Patient?_lastUpdated=2022-06-28&_sort=status"
    }

  @Test
  fun getNextRequestUrl_withLastUpdatedSyncParamHavingGtPrefix_shouldReturnUrlWithExactProvidedLastUpdatedSyncParam() =
    runTest {
      val downloadManager =
        ResourceParamsBasedDownloadWorkManager(
          mapOf(ResourceType.Patient to mapOf(SyncDataParams.LAST_UPDATED_KEY to "gt2022-06-28")),
          TestResourceParamsBasedDownloadWorkManagerContext("2022-07-07"),
        )
      val url = downloadManager.getNextRequest()?.let { (it as UrlDownloadRequest).url }
      url shouldBe "Patient?_lastUpdated=gt2022-06-28&_sort=_lastUpdated"
    }

  @Test
  fun getNextRequestUrl_withNullUpdatedTimeStamp_shouldReturnUrlWithoutLastUpdatedQueryParam() =
    runTest {
      val downloadManager =
        ResourceParamsBasedDownloadWorkManager(
          mapOf(ResourceType.Patient to mapOf("address-city" to "NAIROBI")),
          NoOpResourceParamsBasedDownloadWorkManagerContext,
        )
      val actual = downloadManager.getNextRequest()?.let { (it as UrlDownloadRequest).url }
      actual shouldBe "Patient?address-city=NAIROBI&_sort=_lastUpdated"
    }

  @Test
  fun getNextRequestUrl_withEmptyUpdatedTimeStamp_shouldReturnUrlWithoutLastUpdatedQueryParam() =
    runTest {
      val downloadManager =
        ResourceParamsBasedDownloadWorkManager(
          mapOf(ResourceType.Patient to mapOf("address-city" to "NAIROBI")),
          TestResourceParamsBasedDownloadWorkManagerContext(""),
        )
      val actual = downloadManager.getNextRequest()?.let { (it as UrlDownloadRequest).url }
      actual shouldBe "Patient?address-city=NAIROBI&_sort=_lastUpdated"
    }

  @Test
  fun get_summary_request_urls_should_return_resource_summary_urls() = runTest {
    val downloadManager =
      ResourceParamsBasedDownloadWorkManager(
        mapOf(
          ResourceType.Patient to mapOf("address-city" to "NAIROBI"),
          ResourceType.Immunization to emptyMap(),
          ResourceType.Observation to emptyMap(),
        ),
        TestResourceParamsBasedDownloadWorkManagerContext("2022-03-20"),
      )

    val urls = downloadManager.getSummaryRequestUrls()

    urls.map { it.key } shouldContainExactlyInAnyOrder
      listOf(ResourceType.Patient, ResourceType.Immunization, ResourceType.Observation)
    urls.map { it.value } shouldContainExactlyInAnyOrder
      listOf(
        "Patient?address-city=NAIROBI&_sort=_lastUpdated&_lastUpdated=gt2022-03-20&_summary=count",
        "Immunization?_sort=_lastUpdated&_lastUpdated=gt2022-03-20&_summary=count",
        "Observation?_sort=_lastUpdated&_lastUpdated=gt2022-03-20&_summary=count",
      )
  }

  @Test
  fun process_response_should_throw_exception_including_diagnostics_from_operation_outcome() =
    runTest {
      val downloadManager =
        ResourceParamsBasedDownloadWorkManager(
          emptyMap(),
          NoOpResourceParamsBasedDownloadWorkManagerContext,
        )
      val response =
        OperationOutcome(
          issue =
            listOf(
              OperationOutcome.Issue(
                diagnostics =
                  dev.ohs.fhir.model.r4.String(value = "Server couldn't fulfil the request."),
                code = Enumeration(value = OperationOutcome.IssueType.Exception),
                severity = Enumeration(value = OperationOutcome.IssueSeverity.Error),
              ),
            ),
        )

      val exception =
        assertFailsWith<IllegalStateException> { downloadManager.processResponse(response) }
      exception.message shouldBe "Server couldn't fulfil the request."
    }

  @Test
  fun process_response_should_return_empty_list_for_resource_that_is_not_a_bundle() = runTest {
    val downloadManager =
      ResourceParamsBasedDownloadWorkManager(
        emptyMap(),
        NoOpResourceParamsBasedDownloadWorkManagerContext,
      )
    val response = Binary(contentType = Code(value = "application/json"))

    downloadManager.processResponse(response).shouldBeEmpty()
  }

  @Test
  fun process_response_should_return_empty_list_for_bundle_that_is_not_a_search_set() = runTest {
    val downloadManager =
      ResourceParamsBasedDownloadWorkManager(
        emptyMap(),
        NoOpResourceParamsBasedDownloadWorkManagerContext,
      )
    val response =
      Bundle(
        type = Enumeration(value = Bundle.BundleType.Transaction_Response),
        entry =
          listOf(
            Bundle.Entry(resource = Patient(id = "Patient-Id-001")),
            Bundle.Entry(resource = Patient(id = "Patient-Id-002")),
          ),
      )

    downloadManager.processResponse(response).shouldBeEmpty()
  }

  @Test
  fun process_response_should_return_resources_for_bundle_search_set() = runTest {
    val downloadManager =
      ResourceParamsBasedDownloadWorkManager(
        emptyMap(),
        NoOpResourceParamsBasedDownloadWorkManagerContext,
      )
    val response =
      Bundle(
        type = Enumeration(value = Bundle.BundleType.Searchset),
        entry =
          listOf(
            Bundle.Entry(resource = Patient(id = "Patient-Id-001")),
            Bundle.Entry(resource = Patient(id = "Patient-Id-002")),
          ),
      )

    downloadManager.processResponse(response).map { it.id } shouldContainExactlyInAnyOrder
      listOf("Patient-Id-001", "Patient-Id-002")
  }

  @Test
  fun process_response_should_add_next_request() = runTest {
    val downloadManager =
      ResourceParamsBasedDownloadWorkManager(
        emptyMap(),
        NoOpResourceParamsBasedDownloadWorkManagerContext,
      )
    val response =
      Bundle(
        type = Enumeration(value = Bundle.BundleType.Searchset),
        link =
          listOf(
            Bundle.Link(
              url = Uri(value = "next_url"),
              relation = dev.ohs.fhir.model.r4.String(value = "next"),
            ),
          ),
      )

    downloadManager.processResponse(response)

    downloadManager.getNextRequest() shouldBe DownloadRequest.of("next_url")
  }

  @Test
  fun process_response_should_not_add_next_request_if_next_url_is_missing() = runTest {
    val downloadManager =
      ResourceParamsBasedDownloadWorkManager(
        emptyMap(),
        NoOpResourceParamsBasedDownloadWorkManagerContext,
      )
    val response =
      Bundle(
        type = Enumeration(value = Bundle.BundleType.Searchset),
        entry =
          listOf(
            Bundle.Entry(resource = Patient(id = "Patient-Id-001")),
          ),
      )

    downloadManager.processResponse(response)
    downloadManager.getNextRequest().shouldBeNull()
  }

  @Test
  fun process_response_should_not_save_last_updated_timestamp_if_next_url_is_present() = runTest {
    val context = RecordingResourceParamsBasedDownloadWorkManagerContext()
    val downloadManager = ResourceParamsBasedDownloadWorkManager(emptyMap(), context)

    downloadManager.processResponse(
      searchSet(nextUrl = "next_url", patient("Patient-Id-001", "2022-12-02T10:15:30Z")),
    )

    context.savedTimestamps.shouldBeEmpty()
  }

  @Test
  fun process_response_should_save_latest_last_updated_timestamp_if_next_url_is_missing() =
    runTest {
      val context = RecordingResourceParamsBasedDownloadWorkManagerContext()
      val downloadManager = ResourceParamsBasedDownloadWorkManager(emptyMap(), context)

      downloadManager.processResponse(
        searchSet(
          nextUrl = "next_url",
          patient("Patient-Id-001", "2022-12-02T10:15:30Z"),
          patient("Patient-Id-002", "2022-12-04T10:15:30Z"),
        ),
      )
      downloadManager.processResponse(
        searchSet(nextUrl = null, patient("Patient-Id-003", "2022-12-03T10:15:30Z")),
      )

      context.savedTimestamps shouldBe
        listOf(ResourceType.Patient to Instant.parse("2022-12-04T10:15:30Z").toTimeZoneString())
    }

  @Test
  fun getNextRequest_shouldDiscardLastUpdatedTimestampOfResourceTypeWhoseLastPageWasNotProcessed() =
    runTest {
      val context = RecordingResourceParamsBasedDownloadWorkManagerContext()
      val downloadManager =
        ResourceParamsBasedDownloadWorkManager(
          mapOf(ResourceType.Patient to emptyMap(), ResourceType.Observation to emptyMap()),
          context,
        )

      downloadManager.getNextRequest()
      downloadManager.processResponse(
        searchSet(nextUrl = "next_url", patient("Patient-Id-001", "2022-12-02T10:15:30Z")),
      )
      // The response to this request does not arrive, so the Patient search ends here.
      downloadManager.getNextRequest() shouldBe DownloadRequest.of("next_url")
      downloadManager.getNextRequest()
      downloadManager.processResponse(
        searchSet(
          nextUrl = null,
          Observation(
            id = "Observation-Id-001",
            meta = Meta(lastUpdated = fhirInstant("2022-12-05T10:15:30Z")),
            status = Enumeration(value = Observation.ObservationStatus.Final),
            code = CodeableConcept(),
          ),
        ),
      )

      context.savedTimestamps shouldBe
        listOf(
          ResourceType.Observation to Instant.parse("2022-12-05T10:15:30Z").toTimeZoneString(),
        )
    }

  private fun fhirInstant(iso: String) = FhirInstant(value = FhirDateTime.fromString(iso))

  private fun patient(id: String, lastUpdated: String) =
    Patient(id = id, meta = Meta(lastUpdated = fhirInstant(lastUpdated)))

  private fun searchSet(nextUrl: String?, vararg resources: Resource) =
    Bundle(
      type = Enumeration(value = Bundle.BundleType.Searchset),
      link =
        listOfNotNull(
          nextUrl?.let {
            Bundle.Link(
              url = Uri(value = it),
              relation = dev.ohs.fhir.model.r4.String(value = "next"),
            )
          },
        ),
      entry = resources.map { Bundle.Entry(resource = it) },
    )
}

val NoOpResourceParamsBasedDownloadWorkManagerContext =
  TestResourceParamsBasedDownloadWorkManagerContext(null)

/**
 * A [ResourceParamsBasedDownloadWorkManager.TimestampContext] that keeps what it is given to save.
 */
class RecordingResourceParamsBasedDownloadWorkManagerContext :
  ResourceParamsBasedDownloadWorkManager.TimestampContext {
  val savedTimestamps = mutableListOf<Pair<ResourceType, String?>>()

  override suspend fun saveLastUpdatedTimestamp(resourceType: ResourceType, timestamp: String?) {
    savedTimestamps.add(resourceType to timestamp)
  }

  override suspend fun getLasUpdateTimestamp(resourceType: ResourceType): String? = null
}

class TestResourceParamsBasedDownloadWorkManagerContext(private val lastUpdatedTimeStamp: String?) :
  ResourceParamsBasedDownloadWorkManager.TimestampContext {
  override suspend fun saveLastUpdatedTimestamp(resourceType: ResourceType, timestamp: String?) {}

  override suspend fun getLasUpdateTimestamp(resourceType: ResourceType): String? =
    lastUpdatedTimeStamp
}
