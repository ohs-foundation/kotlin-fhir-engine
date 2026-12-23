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

import co.touchlab.kermit.Logger
import dev.ohs.fhir.engine.sync.DataSource
import dev.ohs.fhir.engine.sync.DownloadWorkManager
import dev.ohs.fhir.engine.sync.ResourceSyncException
import dev.ohs.fhir.model.r4.Bundle
import dev.ohs.fhir.model.r4.terminologies.ResourceType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Implementation of the [dev.ohs.fhir.engine.sync.download.Downloader]. It orchestrates the pre &
 * post processing of resources via [DownloadWorkManager] and downloading of resources via
 * [DataSource]. [dev.ohs.fhir.engine.sync.download.Downloader] clients should call download and
 * listen to the various states emitted by [DownloadWorkManager] as
 * [dev.ohs.fhir.engine.sync.download.DownloadState].
 */
internal class DownloaderImpl(
  private val dataSource: DataSource,
  private val downloadWorkManager: DownloadWorkManager,
) : Downloader {
  override suspend fun download(): Flow<DownloadState> = flow {
    var resourceTypeToDownload: ResourceType = ResourceType.Bundle
    // download count summary of all resources for progress i.e. <type, total, completed>
    val totalResourcesToDownloadCount = getProgressSummary().values.sumOf { it?.value ?: 0 }
    emit(DownloadState.Started(resourceTypeToDownload, totalResourcesToDownloadCount))
    var downloadedResourcesCount = 0
    var request = downloadWorkManager.getNextRequest()
    while (request != null) {
      val downloadState =
        try {
          request.toResourceType()?.let { resourceTypeToDownload = it }
          downloadWorkManager.processResponse(dataSource.download(request)).toList().let {
            downloadedResourcesCount += it.size
            DownloadState.Success(it, totalResourcesToDownloadCount, downloadedResourcesCount)
          }
        } catch (exception: Exception) {
          Logger.e(exception) { exception.message ?: "Error downloading resource" }
          DownloadState.Failure(
            ResourceSyncException(resourceTypeToDownload, exception.message ?: "Unknown Exception"),
          )
        }
      emit(downloadState)
      request = downloadWorkManager.getNextRequest()
    }
  }

  /**
   * Returns the resource type named last in the path of the request's URL, or first in its `_type`
   * parameter when the path names none, or null when neither names one, as in a link to the next
   * page of a search.
   */
  private fun DownloadRequest.toResourceType(): ResourceType? =
    when (this) {
      is UrlDownloadRequest ->
        url.substringBefore('?').split('/').asReversed().firstNotNullOfOrNull {
          it.toResourceTypeOrNull()
        }
          ?: url
            .substringAfter('?', "")
            .split('&')
            .firstOrNull { it.startsWith("_type=") }
            ?.substringAfter('=')
            ?.split(",", "%2C", ignoreCase = true)
            ?.firstNotNullOfOrNull { it.toResourceTypeOrNull() }
      is BundleDownloadRequest -> ResourceType.Bundle
    }

  private fun String.toResourceTypeOrNull(): ResourceType? =
    ResourceType.entries.firstOrNull { it.name.equals(this, ignoreCase = true) }

  private suspend fun getProgressSummary() =
    downloadWorkManager
      .getSummaryRequestUrls()
      .map { summary ->
        summary.key to
          runCatching { dataSource.download(DownloadRequest.of(summary.value)) }
            .onFailure { exception ->
              Logger.e(exception) { exception.message ?: "Error downloading resource" }
            }
            .getOrNull()
            .takeIf { it is Bundle }
            ?.let { (it as Bundle).total }
      }
      .also { Logger.i("Download summary ${it.joinToString()}") }
      .toMap()
}
