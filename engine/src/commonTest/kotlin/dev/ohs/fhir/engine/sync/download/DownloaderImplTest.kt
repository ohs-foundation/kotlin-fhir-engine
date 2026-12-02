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

import dev.ohs.fhir.engine.sync.DataSource
import dev.ohs.fhir.engine.sync.DownloadWorkManager
import dev.ohs.fhir.engine.sync.upload.request.UploadRequest
import dev.ohs.fhir.model.r4.Bundle
import dev.ohs.fhir.model.r4.Code
import dev.ohs.fhir.model.r4.CodeableConcept
import dev.ohs.fhir.model.r4.Coding
import dev.ohs.fhir.model.r4.Condition
import dev.ohs.fhir.model.r4.Encounter
import dev.ohs.fhir.model.r4.Enumeration
import dev.ohs.fhir.model.r4.Observation
import dev.ohs.fhir.model.r4.OperationOutcome
import dev.ohs.fhir.model.r4.Patient
import dev.ohs.fhir.model.r4.Reference
import dev.ohs.fhir.model.r4.Resource
import dev.ohs.fhir.model.r4.String as FhirR4String
import dev.ohs.fhir.model.r4.Uri
import dev.ohs.fhir.model.r4.terminologies.ResourceType
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlin.test.Ignore
import kotlin.test.Test
import kotlinx.coroutines.flow.collectIndexed
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

class DownloaderImplTest {

  @Test
  fun downloaderShouldDownloadAllTheRequestsEvenWhenSomeFail() = runTest {
    val downloadRequests =
      listOf(
        DownloadRequest.of("Patient"),
        DownloadRequest.of("Encounter"),
        DownloadRequest.of("Medication/med-123-that-fails"),
        DownloadRequest.of(bundleOf("Observation/ob-123", "Condition/con-123")),
      )

    val testDataSource: DataSource =
      object : DataSource {
        private fun download(path: String): Resource {
          return when (path) {
            "Patient" ->
              Bundle(
                type = Enumeration(value = Bundle.BundleType.Searchset),
                entry =
                  listOf(
                    Bundle.Entry(resource = Patient(id = "pa-123")),
                  ),
              )
            "Encounter" ->
              Bundle(
                type = Enumeration(value = Bundle.BundleType.Searchset),
                entry =
                  listOf(
                    Bundle.Entry(
                      resource =
                        Encounter(
                          id = "en-123",
                          status = Enumeration(value = Encounter.EncounterStatus.Planned),
                          `class` =
                            Coding(
                              code = Code(value = "AMB"),
                              display = FhirR4String(value = "ambulatory"),
                            ),
                          subject =
                            Reference(
                              reference = FhirR4String(value = "Patient/pa-123"),
                            ),
                        ),
                    ),
                  ),
              )
            "Medication/med-123-that-fails" ->
              OperationOutcome(
                issue =
                  listOf(
                    OperationOutcome.Issue(
                      severity = Enumeration(value = OperationOutcome.IssueSeverity.Fatal),
                      code = Enumeration(value = OperationOutcome.IssueType.Exception),
                      diagnostics = FhirR4String(value = "Resource not found."),
                    ),
                  ),
              )
            else ->
              OperationOutcome(
                issue =
                  listOf(
                    OperationOutcome.Issue(
                      severity = Enumeration(value = OperationOutcome.IssueSeverity.Error),
                      code = Enumeration(value = OperationOutcome.IssueType.Invalid),
                      diagnostics = FhirR4String(value = "Unknown"),
                    ),
                  ),
              )
          }
        }

        private fun download(bundle: Bundle): Resource {
          return Bundle(
            type = Enumeration(value = Bundle.BundleType.Batch_Response),
            entry =
              listOf(
                Bundle.Entry(
                  resource =
                    Observation(
                      id = "ob-123",
                      status = Enumeration(value = Observation.ObservationStatus.Registered),
                      code = CodeableConcept(),
                      subject =
                        Reference(
                          reference = FhirR4String(value = "Patient/pq-123"),
                        ),
                    ),
                ),
                Bundle.Entry(
                  resource =
                    Condition(
                      id = "con-123",
                      subject =
                        Reference(
                          reference = FhirR4String(value = "Patient/pq-123"),
                        ),
                    ),
                ),
              ),
          )
        }

        override suspend fun download(downloadRequest: DownloadRequest) =
          when (downloadRequest) {
            is UrlDownloadRequest -> download(downloadRequest.url)
            is BundleDownloadRequest -> download(downloadRequest.bundle)
          }

        override suspend fun upload(request: UploadRequest): Resource {
          throw UnsupportedOperationException()
        }
      }

    val downloader = DownloaderImpl(testDataSource, TestDownloadWorkManager(downloadRequests))

    val result = mutableListOf<Resource>()
    downloader.download().collectIndexed { _, value ->
      if (value is DownloadState.Success) {
        result.addAll(value.resources)
      }
    }

    result.map { it.id } shouldContainExactly listOf("pa-123", "en-123", "ob-123", "con-123")
  }

  @Test
  fun downloaderShouldEmitAllTheStatesForRequestsWhetherTheyPassOrFail() = runTest {
    val downloadRequests =
      listOf(
        DownloadRequest.of("Patient"),
        DownloadRequest.of("Encounter"),
        DownloadRequest.of("Medication/med-123-that-fails"),
        DownloadRequest.of(bundleOf("Observation/ob-123", "Condition/con-123")),
      )

    val testDataSource: DataSource =
      object : DataSource {
        private fun download(path: String): Resource {
          return when (path) {
            "Patient" ->
              Bundle(
                type = Enumeration(value = Bundle.BundleType.Searchset),
                entry =
                  listOf(
                    Bundle.Entry(resource = Patient(id = "pa-123")),
                  ),
              )
            "Encounter" ->
              Bundle(
                type = Enumeration(value = Bundle.BundleType.Searchset),
                entry =
                  listOf(
                    Bundle.Entry(
                      resource =
                        Encounter(
                          id = "en-123",
                          status = Enumeration(value = Encounter.EncounterStatus.Planned),
                          `class` =
                            Coding(
                              code = Code(value = "AMB"),
                              display = FhirR4String(value = "ambulatory"),
                            ),
                          subject =
                            Reference(
                              reference = FhirR4String(value = "Patient/pa-123"),
                            ),
                        ),
                    ),
                  ),
              )
            "Medication/med-123-that-fails" ->
              OperationOutcome(
                issue =
                  listOf(
                    OperationOutcome.Issue(
                      severity = Enumeration(value = OperationOutcome.IssueSeverity.Fatal),
                      code = Enumeration(value = OperationOutcome.IssueType.Exception),
                      diagnostics = FhirR4String(value = "Resource not found."),
                    ),
                  ),
              )
            else ->
              OperationOutcome(
                issue =
                  listOf(
                    OperationOutcome.Issue(
                      severity = Enumeration(value = OperationOutcome.IssueSeverity.Error),
                      code = Enumeration(value = OperationOutcome.IssueType.Invalid),
                      diagnostics = FhirR4String(value = "Unknown"),
                    ),
                  ),
              )
          }
        }

        private fun download(bundle: Bundle): Resource {
          return Bundle(
            type = Enumeration(value = Bundle.BundleType.Batch_Response),
            entry =
              listOf(
                Bundle.Entry(
                  resource =
                    Observation(
                      id = "ob-123",
                      status = Enumeration(value = Observation.ObservationStatus.Registered),
                      code = CodeableConcept(),
                      subject =
                        Reference(
                          reference = FhirR4String(value = "Patient/pq-123"),
                        ),
                    ),
                ),
                Bundle.Entry(
                  resource =
                    Condition(
                      id = "con-123",
                      subject =
                        Reference(
                          reference = FhirR4String(value = "Patient/pq-123"),
                        ),
                    ),
                ),
              ),
          )
        }

        override suspend fun download(downloadRequest: DownloadRequest) =
          when (downloadRequest) {
            is UrlDownloadRequest -> download(downloadRequest.url)
            is BundleDownloadRequest -> download(downloadRequest.bundle)
          }

        override suspend fun upload(request: UploadRequest): Resource {
          throw UnsupportedOperationException()
        }
      }
    val downloader = DownloaderImpl(testDataSource, TestDownloadWorkManager(downloadRequests))

    val result = mutableListOf<DownloadState>()
    downloader.download().collectIndexed { _, value -> result.add(value) }

    result.map { it::class } shouldContainExactly
      listOf(
        DownloadState.Started::class,
        DownloadState.Success::class,
        DownloadState.Success::class,
        DownloadState.Failure::class,
        DownloadState.Success::class,
      )

    result.filterIsInstance<DownloadState.Success>().map { it.completed } shouldContainExactly
      listOf(1, 2, 4)
  }

  // ResourceSyncException keeps only the exception message, so a failure without one reaches the
  // app as Unknown Exception. Enable once the exception itself is kept.
  @Ignore
  @Test
  fun downloaderShouldKeepTheCauseOfAFailureWithoutAMessage() = runTest {
    val testDataSource =
      object : DataSource {
        override suspend fun download(downloadRequest: DownloadRequest): Resource =
          throw IllegalStateException()

        override suspend fun upload(request: UploadRequest): Resource {
          throw UnsupportedOperationException()
        }
      }
    val downloader =
      DownloaderImpl(testDataSource, TestDownloadWorkManager(listOf(DownloadRequest.of("Patient"))))

    val failure = downloader.download().toList().filterIsInstance<DownloadState.Failure>().single()

    failure.syncError.exceptionStacktrace.shouldNotBeNull() shouldContain "IllegalStateException"
  }

  @Test
  fun downloaderShouldReportAFailedRequestForTheResourceTypeInItsPath() = runTest {
    val downloader =
      DownloaderImpl(
        failingDataSource,
        TestDownloadWorkManager(
          listOf(DownloadRequest.of("MedicationRequest?_sort=_lastUpdated&_bundletype=searchset")),
        ),
      )

    val failure = downloader.download().toList().filterIsInstance<DownloadState.Failure>().single()

    failure.syncError.resourceType shouldBe ResourceType.MedicationRequest
  }

  @Test
  fun downloaderShouldReportAFailedRequestForTheLastResourceTypeInItsPath() = runTest {
    val downloader =
      DownloaderImpl(
        failingDataSource,
        TestDownloadWorkManager(listOf(DownloadRequest.of("Patient/123/Observation?code=x"))),
      )

    val failure = downloader.download().toList().filterIsInstance<DownloadState.Failure>().single()

    failure.syncError.resourceType shouldBe ResourceType.Observation
  }

  @Test
  fun downloaderShouldReportAFailedNextPageForTheResourceTypeOfTheSearch() = runTest {
    val nextPage = "http://server/fhir?_getpages=1&_getpagesoffset=2&_count=2&_bundletype=searchset"
    val testDataSource =
      object : DataSource {
        override suspend fun download(downloadRequest: DownloadRequest): Resource =
          if ((downloadRequest as UrlDownloadRequest).url == nextPage) {
            throw IllegalStateException("The page failed")
          } else {
            Bundle(type = Enumeration(value = Bundle.BundleType.Searchset))
          }

        override suspend fun upload(request: UploadRequest): Resource {
          throw UnsupportedOperationException()
        }
      }
    val downloader =
      DownloaderImpl(
        testDataSource,
        TestDownloadWorkManager(
          listOf(DownloadRequest.of("Patient?_sort=_lastUpdated"), DownloadRequest.of(nextPage)),
        ),
      )

    val failure = downloader.download().toList().filterIsInstance<DownloadState.Failure>().single()

    failure.syncError.resourceType shouldBe ResourceType.Patient
  }

  @Test
  fun downloaderShouldDownloadANextPageWhoseUrlNamesNoResourceType() = runTest {
    val nextPage = "http://server/fhir?_getpages=1&_getpagesoffset=2&_count=2"
    val requested = mutableListOf<String>()
    val testDataSource =
      object : DataSource {
        override suspend fun download(downloadRequest: DownloadRequest): Resource {
          requested.add((downloadRequest as UrlDownloadRequest).url)
          return Bundle(type = Enumeration(value = Bundle.BundleType.Searchset))
        }

        override suspend fun upload(request: UploadRequest): Resource {
          throw UnsupportedOperationException()
        }
      }
    val downloader =
      DownloaderImpl(
        testDataSource,
        TestDownloadWorkManager(
          listOf(DownloadRequest.of("Patient?_sort=_lastUpdated"), DownloadRequest.of(nextPage)),
        ),
      )

    val states = downloader.download().toList()

    requested shouldContainExactly listOf("Patient?_sort=_lastUpdated", nextPage)
    states.filterIsInstance<DownloadState.Failure>().shouldBeEmpty()
  }

  @Test
  fun downloaderShouldReportAFailedSearchWithNoTypeInItsPathForTheTypeInItsTypeParameter() =
    runTest {
      val search = "http://server/fhir?_type=Patient&_lastUpdated=gt2026-01-01"
      val testDataSource =
        object : DataSource {
          override suspend fun download(downloadRequest: DownloadRequest): Resource =
            if ((downloadRequest as UrlDownloadRequest).url == search) {
              throw IllegalStateException("The search failed")
            } else {
              Bundle(type = Enumeration(value = Bundle.BundleType.Searchset))
            }

          override suspend fun upload(request: UploadRequest): Resource {
            throw UnsupportedOperationException()
          }
        }
      val downloader =
        DownloaderImpl(
          testDataSource,
          TestDownloadWorkManager(
            listOf(DownloadRequest.of("Encounter"), DownloadRequest.of(search)),
          ),
        )

      val failure =
        downloader.download().toList().filterIsInstance<DownloadState.Failure>().single()

      failure.syncError.resourceType shouldBe ResourceType.Patient
    }

  @Test
  fun downloaderShouldReportAFailedSearchForTheFirstOfSeveralTypesInItsTypeParameter() = runTest {
    val downloader =
      DownloaderImpl(
        failingDataSource,
        TestDownloadWorkManager(listOf(DownloadRequest.of("?_type=Observation,Patient"))),
      )

    val failure = downloader.download().toList().filterIsInstance<DownloadState.Failure>().single()

    failure.syncError.resourceType shouldBe ResourceType.Observation
  }

  private val failingDataSource =
    object : DataSource {
      override suspend fun download(downloadRequest: DownloadRequest): Resource =
        throw IllegalStateException("The request failed")

      override suspend fun upload(request: UploadRequest): Resource {
        throw UnsupportedOperationException()
      }
    }

  companion object {

    private fun bundleOf(vararg getRequest: String) =
      Bundle(
        type = Enumeration(value = Bundle.BundleType.Batch),
        entry =
          getRequest.map {
            Bundle.Entry(
              request =
                Bundle.Entry.Request(
                  method = Enumeration(value = Bundle.HTTPVerb.Get),
                  url = Uri(value = it),
                ),
            )
          },
      )
  }
}

class TestDownloadWorkManager(downloadRequests: List<DownloadRequest>) : DownloadWorkManager {
  private val queue = ArrayDeque(downloadRequests)

  override suspend fun getNextRequest(): DownloadRequest? = queue.removeFirstOrNull()

  override suspend fun getSummaryRequestUrls() = emptyMap<ResourceType, String>()

  override suspend fun processResponse(response: Resource): Collection<Resource> {
    if (response is OperationOutcome) {
      throw RuntimeException(response.issue.firstOrNull()?.diagnostics?.value)
    }
    if (response is Bundle) {
      return response.entry.mapNotNull { it.resource }
    }
    return emptyList()
  }
}
