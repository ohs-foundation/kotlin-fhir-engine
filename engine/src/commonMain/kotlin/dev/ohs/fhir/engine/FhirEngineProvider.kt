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
package dev.ohs.fhir.engine

import dev.ohs.fhir.engine.db.impl.DatabaseConfig
import dev.ohs.fhir.engine.db.impl.DatabaseImpl
import dev.ohs.fhir.engine.db.impl.isDatabaseEncryptionSupported
import dev.ohs.fhir.engine.impl.FhirEngineImpl
import dev.ohs.fhir.engine.index.ResourceIndexer
import dev.ohs.fhir.engine.index.SearchParamDefinition
import dev.ohs.fhir.engine.index.SearchParamDefinitionsProviderImpl
import dev.ohs.fhir.engine.sync.DataSource
import dev.ohs.fhir.engine.sync.FhirDataStore
import dev.ohs.fhir.engine.sync.getDataStore
import dev.ohs.fhir.engine.sync.remote.FhirHttpDataSource
import dev.ohs.fhir.engine.sync.remote.KtorHttpService
import dev.ohs.fhir.model.r4.terminologies.ResourceType

/**
 * Provides singleton access to the [FhirEngine] instance.
 *
 * Initialize with [init] before calling [getInstance]. On Android, pass the application `Context`
 * as `platformContext`. On Desktop and iOS, the parameter is ignored.
 *
 * ```
 * // Initialize (once, e.g. in Application.onCreate on Android)
 * FhirEngineProvider.init(FhirEngineConfiguration())
 *
 * val fhirEngine = FhirEngineProvider.getInstance(context)
 * ```
 */
object FhirEngineProvider {
  private var configuration: FhirEngineConfiguration? = null
  private var fhirEngine: FhirEngine? = null
  private var dataSource: DataSource? = null
  private var fhirDataStore: FhirDataStore? = null
  private var platformContext: Any = Unit
  private var searchParamProvider: SearchParamDefinitionsProviderImpl? = null

  /**
   * Initializes the [FhirEngineProvider] with the given [configuration].
   *
   * This must be called before [getInstance].
   *
   * @throws UnsupportedOperationException if encryption is requested on a platform that cannot
   *   encrypt, or on iOS when the app does not link SQLCipher.
   * @throws IllegalStateException if called again after initialization.
   */
  // Declared so Swift receives these as errors instead of the app aborting.
  @Throws(UnsupportedOperationException::class, IllegalStateException::class)
  fun init(configuration: FhirEngineConfiguration, platformContext: Any = Unit) {
    if (configuration.enableEncryption && !isDatabaseEncryptionSupported) {
      throw UnsupportedOperationException(
        "Database encryption is not available. Desktop and web cannot encrypt, and an iOS app must link SQLCipher.",
      )
    }
    check(this.configuration == null) { "FhirEngineProvider has already been initialized." }
    this.configuration = configuration
    this.platformContext = platformContext
    this.fhirDataStore =
      FhirDataStore(getDataStore(platformContext, configuration.storageDirectory))
  }

  fun isInitialized() = configuration != null

  fun isNotInitialized() = !isInitialized()

  /**
   * Returns the [FhirEngine] instance, creating it if necessary.
   *
   * @param platformContext Platform-specific context. On Android, this should be the application
   *   `Context`. On Desktop and iOS, pass `Unit` or omit.
   * @throws IllegalStateException if [init] was not called, or if a database stored with the other
   *   encryption setting exists.
   */
  @Throws(IllegalStateException::class)
  fun getInstance(platformContext: Any = Unit): FhirEngine {
    val config =
      checkNotNull(configuration) {
        "FhirEngineProvider not initialized. Call FhirEngineProvider.init() first."
      }
    val context = if (platformContext == Unit) this.platformContext else platformContext
    if (fhirEngine == null) {
      fhirEngine = buildFhirEngine(context, config)
    }
    return fhirEngine!!
  }

  /**
   * Returns the [DataSource] instance, or `null` if no [ServerConfiguration] was provided.
   *
   * Only available after [init] has been called.
   */
  @PublishedApi
  internal fun getDataSource(): DataSource? {
    checkNotNull(configuration) {
      "FhirEngineProvider not initialized. Call FhirEngineProvider.init() first."
    }
    return dataSource
  }

  fun getFhirDataStore(): FhirDataStore =
    checkNotNull(fhirDataStore) {
      "FhirEngineProvider not initialized. Call FhirEngineProvider.init() first."
    }

  /**
   * Returns the [SearchParamDefinitionsProvider] created when the [FhirEngine] was built (which
   * includes any custom search parameters), or `null` if the engine hasn't been created yet. Used
   * by `XFhirQueryTranslator`.
   */
  internal fun getSearchParamProvider(): SearchParamDefinitionsProviderImpl? = searchParamProvider

  /**
   * Returns the active [SearchParamDefinition]s for [resourceType], including any custom search
   * parameters registered in [FhirEngineConfiguration], or the standard FHIR R4 definitions if the
   * engine has not been created yet.
   */
  fun getSearchParamDefinitions(resourceType: ResourceType): List<SearchParamDefinition> =
    (searchParamProvider ?: SearchParamDefinitionsProviderImpl()).getByResourceType(
      resourceType.name,
    )

  /**
   * Closes the database and the data source, and returns the provider to its uninitialized state.
   *
   * [init] must be called again before the next [getInstance], and any [FhirEngine] held from
   * before the reset is unusable.
   *
   * Limits:
   * - On web the database is not closed (see [canCloseDatabaseOnReset]), so only an in-memory store
   *   (`testMode`) can be opened again in the same page.
   * - The persisted `DataStore` is a process-level singleton and keeps its sync watermarks. Use a
   *   new `storageDirectory` to start without them.
   */
  @FhirEngineTestApi
  fun cleanup() {
    (fhirEngine as? FhirEngineImpl)?.closeDatabase()
    dataSource?.close()
    fhirEngine = null
    dataSource = null
    configuration = null
    platformContext = Unit
    searchParamProvider = null
    fhirDataStore = null
  }

  private fun buildFhirEngine(
    platformContext: Any,
    config: FhirEngineConfiguration,
  ): FhirEngine {
    val searchParamDefinitionsProvider =
      SearchParamDefinitionsProviderImpl(customParams = buildCustomParamsMap(config))
    searchParamProvider = searchParamDefinitionsProvider
    val resourceIndexer = ResourceIndexer(searchParamDefinitionsProvider)
    val database =
      DatabaseImpl(
        platformContext,
        resourceIndexer,
        config.storageDirectory,
        DatabaseConfig(
          inMemory = config.testMode,
          encrypt = config.enableEncryption,
          errorStrategy = config.databaseErrorStrategy,
        ),
      )

    config.serverConfiguration?.let { serverConfig ->
      dataSource =
        FhirHttpDataSource(
          KtorHttpService.builder(serverConfig.baseUrl, serverConfig.networkConfiguration)
            .setAuthenticator(serverConfig.authenticator)
            .setHttpLogger(serverConfig.httpLogger)
            .build(),
        )
    }

    return FhirEngineImpl(database, fhirDataStore)
  }

  private fun buildCustomParamsMap(
    config: FhirEngineConfiguration,
  ): Map<String, List<SearchParamDefinition>> {
    val params = config.customSearchParameters ?: return emptyMap()
    return params.groupBy { it.path.substringBefore(".") }
  }
}
