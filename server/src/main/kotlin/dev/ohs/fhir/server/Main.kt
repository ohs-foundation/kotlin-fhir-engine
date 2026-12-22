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

import co.touchlab.kermit.Logger
import dev.ohs.fhir.engine.FhirEngineConfiguration
import dev.ohs.fhir.engine.FhirEngineProvider
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer

private val logger = Logger.withTag("FhirServerMain")

/**
 * Minimal standalone launcher for local development, testing, and codelabs.
 *
 * Defaults to binding on `127.0.0.1:8080` so the unauthenticated skeleton server is not exposed on
 * external network interfaces.
 *
 * Environment variables:
 * - `FHIR_SERVER_HOST` (default `127.0.0.1`)
 * - `FHIR_SERVER_PORT` (default `8080`)
 * - `FHIR_SERVER_STORAGE_DIR` (optional path for SQLite storage)
 * - `FHIR_SERVER_IN_MEMORY` (`true` to run with an in-memory SQLite database; default `false`)
 */
fun main() {
  val host = System.getenv("FHIR_SERVER_HOST")?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
  val port = System.getenv("FHIR_SERVER_PORT")?.toIntOrNull() ?: 8080
  val storageDir = System.getenv("FHIR_SERVER_STORAGE_DIR")?.takeIf { it.isNotBlank() }
  val inMemory = System.getenv("FHIR_SERVER_IN_MEMORY")?.equals("true", ignoreCase = true) == true

  // TODO(security): For non-local deployments, configure authentication, authorization, TLS, and
  // rate limiting in the host Ktor Application rather than exposing this standalone launcher
  // directly.
  if (host != "127.0.0.1" && host != "localhost") {
    logger.w {
      "Binding unauthenticated skeleton FHIR server to '$host'. " +
        "Place behind an authenticating reverse proxy or add Ktor auth plugins."
    }
  }

  FhirEngineProvider.init(
    FhirEngineConfiguration(
      testMode = inMemory,
      storageDirectory = storageDir,
    ),
  )
  val engine = FhirEngineProvider.getInstance()
  val config = FhirServerConfig(baseUrl = "http://$host:$port")

  logger.i { "Starting skeleton FHIR R4 server at http://$host:$port (inMemory=$inMemory)" }
  embeddedServer(CIO, host = host, port = port) {
      configureFhirServer(engine = engine, config = config)
    }
    .start(wait = true)
}
