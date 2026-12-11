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

import dev.ohs.fhir.engine.FhirEngineProvider
import dev.ohs.fhir.engine.index.SearchParamDefinition
import dev.ohs.fhir.model.r4.terminologies.ResourceType

/**
 * Configuration for the skeleton Ktor FHIR R4 server module.
 *
 * TODO(security): This skeleton module focuses on FHIR HTTP routing and storage semantics. Before
 *   deploying beyond localhost (`127.0.0.1`), wrap [fhirServer] with host-application
 *   authentication (e.g., OAuth 2.0 / SMART on FHIR / JWT via Ktor Authentication),
 *   authorization/compartment checks, TLS termination, strict CORS allow-listing, and rate
 *   limiting.
 */
data class FhirServerConfig(
  /**
   * Optional public base URL (without trailing slash) used in `Location` headers and `Bundle.link`
   * URLs. When null, relative URLs or the incoming request origin are used.
   */
  val baseUrl: String? = null,
  /** Default `_count` when a search request does not specify one. */
  val defaultPageSize: Int = 20,
  /** Upper bound for `_count` to guard against oversized search responses. */
  val maxPageSize: Int = 100,
  /** Maximum accepted request payload size in bytes. */
  val maxRequestBodyBytes: Long = 10L * 1024 * 1024,
  /** Maximum operations allowed in a single RFC 6902 JSON Patch document. */
  val maxPatchOperations: Int = 500,
  /** Maximum entries allowed in a single `batch` or `transaction` Bundle. */
  val maxBundleEntries: Int = 500,
  /** Server name advertised in `GET /metadata`. */
  val serverName: String = "Kotlin FHIR Engine Ktor Server",
  /** Server version advertised in `GET /metadata`. */
  val serverVersion: String = "0.1.0-skeleton",
  /**
   * Lookup function returning search parameter definitions for a [ResourceType]. Defaults to
   * [FhirEngineProvider.getSearchParamDefinitions].
   */
  val searchParamLookup: (ResourceType) -> List<SearchParamDefinition> =
    FhirEngineProvider::getSearchParamDefinitions,
) {
  init {
    require(defaultPageSize > 0) { "defaultPageSize must be positive." }
    require(maxPageSize >= defaultPageSize) { "maxPageSize must be >= defaultPageSize." }
    require(maxRequestBodyBytes > 0) { "maxRequestBodyBytes must be positive." }
    require(maxPatchOperations > 0) { "maxPatchOperations must be positive." }
    require(maxBundleEntries > 0) { "maxBundleEntries must be positive." }
  }
}
