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

import dev.ohs.fhir.engine.lastUpdated
import dev.ohs.fhir.engine.resourceType
import dev.ohs.fhir.engine.sync.DownloadWorkManager
import dev.ohs.fhir.engine.sync.GREATER_THAN_PREFIX
import dev.ohs.fhir.engine.sync.ParamMap
import dev.ohs.fhir.engine.sync.SyncDataParams
import dev.ohs.fhir.engine.sync.concatParams
import dev.ohs.fhir.engine.toTimeZoneString
import dev.ohs.fhir.model.r4.Bundle
import dev.ohs.fhir.model.r4.OperationOutcome
import dev.ohs.fhir.model.r4.Resource
import dev.ohs.fhir.model.r4.terminologies.ResourceType
import kotlin.time.Instant

typealias ResourceSearchParams = Map<ResourceType, ParamMap>

/**
 * [DownloadWorkManager] implementation based on the provided [ResourceSearchParams] to generate
 * [Resource] search queries and parse [Bundle.BundleType.Searchset] type [Bundle]. This
 * implementation takes a DFS approach and downloads all available resources for a particular
 * [ResourceType] before moving on to the next [ResourceType].
 *
 * The last updated timestamp of a [ResourceType] is saved to the [TimestampContext] when a page
 * with no `next` link arrives, and not after each page: the next download asks for resources
 * updated after the saved timestamp, so saving it for a page whose later pages then fail to
 * download would leave out the resources on those pages that have the same timestamp.
 */
class ResourceParamsBasedDownloadWorkManager(
  syncParams: ResourceSearchParams,
  val context: TimestampContext,
) : DownloadWorkManager {
  private val resourcesToDownloadWithSearchParams = ArrayDeque(syncParams.entries)
  private val urlOfTheNextPagesToDownloadForAResource = ArrayDeque<String>()

  /**
   * The latest last updated timestamp of each [ResourceType] in the pages processed since the
   * current search began.
   */
  private val lastUpdatedTimestamps = mutableMapOf<ResourceType, Instant>()

  override suspend fun getNextRequest(): DownloadRequest? {
    if (urlOfTheNextPagesToDownloadForAResource.isNotEmpty()) {
      return urlOfTheNextPagesToDownloadForAResource.removeFirstOrNull()?.let {
        DownloadRequest.of(it)
      }
    }

    // Timestamps still held here are from a search that did not reach its last page.
    lastUpdatedTimestamps.clear()
    return resourcesToDownloadWithSearchParams.removeFirstOrNull()?.let { (resourceType, params) ->
      val newParams =
        params.toMutableMap().apply { putAll(getLastUpdatedParam(resourceType, params, context)) }

      DownloadRequest.of("${resourceType.name}?${newParams.concatParams()}")
    }
  }

  /**
   * Returns the map of resourceType and URL for summary of total count for each download request
   */
  override suspend fun getSummaryRequestUrls(): Map<ResourceType, String> {
    return resourcesToDownloadWithSearchParams.associate { (resourceType, params) ->
      val newParams =
        params.toMutableMap().apply {
          putAll(getLastUpdatedParam(resourceType, params, context))
          putAll(getSummaryParam(params))
        }

      resourceType to "${resourceType.name}?${newParams.concatParams()}"
    }
  }

  private suspend fun getLastUpdatedParam(
    resourceType: ResourceType,
    params: ParamMap,
    context: TimestampContext,
  ): MutableMap<String, String> {
    val newParams = mutableMapOf<String, String>()
    if (!params.containsKey(SyncDataParams.SORT_KEY)) {
      newParams[SyncDataParams.SORT_KEY] = SyncDataParams.LAST_UPDATED_KEY
    }
    if (!params.containsKey(SyncDataParams.LAST_UPDATED_KEY)) {
      val lastUpdate = context.getLasUpdateTimestamp(resourceType)
      if (!lastUpdate.isNullOrEmpty()) {
        newParams[SyncDataParams.LAST_UPDATED_KEY] = "$GREATER_THAN_PREFIX$lastUpdate"
      }
    }
    return newParams
  }

  private fun getSummaryParam(params: ParamMap): MutableMap<String, String> {
    val newParams = mutableMapOf<String, String>()
    if (!params.containsKey(SyncDataParams.SUMMARY_KEY)) {
      newParams[SyncDataParams.SUMMARY_KEY] = SyncDataParams.SUMMARY_COUNT_VALUE
    }
    return newParams
  }

  override suspend fun processResponse(response: Resource): Collection<Resource> {
    if (response is OperationOutcome) {
      throw IllegalStateException(response.issue.firstOrNull()?.diagnostics?.value)
    }

    if ((response !is Bundle || response.type.value != Bundle.BundleType.Searchset)) {
      return emptyList()
    }

    val nextUrl =
      response.link.firstOrNull { component -> component.relation.value == "next" }?.url?.value
    nextUrl?.let { urlOfTheNextPagesToDownloadForAResource.add(it) }

    val resources = response.entry.mapNotNull { it.resource }
    resources
      .groupBy { ResourceType.valueOf(it.resourceType) }
      .forEach { (resourceType, resourcesOfType) ->
        val latest = resourcesOfType.mapNotNull { it.lastUpdated }.maxOrNull() ?: return@forEach
        val held = lastUpdatedTimestamps[resourceType]
        if (held == null || latest > held) lastUpdatedTimestamps[resourceType] = latest
      }
    if (nextUrl == null) {
      lastUpdatedTimestamps.forEach { (resourceType, timestamp) ->
        context.saveLastUpdatedTimestamp(resourceType, timestamp.toTimeZoneString())
      }
      lastUpdatedTimestamps.clear()
    }
    return resources
  }

  interface TimestampContext {
    suspend fun saveLastUpdatedTimestamp(resourceType: ResourceType, timestamp: String?)

    suspend fun getLasUpdateTimestamp(resourceType: ResourceType): String?
  }
}
