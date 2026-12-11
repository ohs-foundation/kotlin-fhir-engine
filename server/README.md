# Skeleton Ktor FHIR Server (`:server`)

A minimal Ktor FHIR R4 server module built on top of `:engine` (`kotlin-fhir-engine`).

## Running locally

```bash
./gradlew :server:run
```

The standalone launcher binds to `127.0.0.1:8080` by default. Optional environment variables:

- `FHIR_SERVER_HOST` — bind address (default `127.0.0.1`)
- `FHIR_SERVER_PORT` — bind port (default `8080`)
- `FHIR_SERVER_STORAGE_DIR` — SQLite storage directory
- `FHIR_SERVER_IN_MEMORY` — set to `true` for an ephemeral in-memory database

## Embedding in a Ktor application

```kotlin
FhirEngineProvider.init(FhirEngineConfiguration(storageDirectory = "/path/to/data"))
val fhirEngine = FhirEngineProvider.getInstance()

embeddedServer(CIO, host = "127.0.0.1", port = 8080) {
  configureFhirServer(
    engine = fhirEngine,
    config = FhirServerConfig(baseUrl = "http://127.0.0.1:8080"),
  )
}.start(wait = true)
```

To wrap the FHIR endpoints in your own Ktor authentication/routing plugins, mount `Route.fhirServer(engine, config)` directly inside `routing { ... }`.

## What this skeleton supports

- `GET /metadata` — minimal FHIR R4 `CapabilityStatement`
- Instance CRUD: `POST /{type}`, `GET /{type}/{id}`, `PUT /{type}/{id}` (upsert), `PATCH /{type}/{id}` (RFC 6902 `add`/`replace`/`remove`), `DELETE /{type}/{id}`
- Optimistic locking via `ETag` and `If-Match`
- Type search: `GET /{type}?...` and `POST /{type}/_search` with standard/custom search parameters, `:exact`/`:contains`, comparators (`eq`/`ne`/`gt`/`lt`/`ge`/`le`/`sa`/`eb`/`ap`), comma `OR`, repeated `AND`, `_sort`, `_count`, `_offset` pagination links, and `_summary=count`
- `POST /` — `transaction` and `batch` Bundles (including `Binary` JSON Patch entries)

## Not in this skeleton (deferred)

- Resource history (`_history`, `vread`) and `410 Gone` delete tombstones
- Authentication, authorization, compartment scoping, and rate limiting (add via host Ktor plugins before exposing beyond `127.0.0.1`)
- Upstream clinic relay sync semantics and `LocalChange` retention/pruning
