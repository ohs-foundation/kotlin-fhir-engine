# Kotlin FHIR Engine

[![Release](https://img.shields.io/maven-central/v/dev.ohs.fhir/fhir-engine?color=yellow&label=fhir-engine)](https://central.sonatype.com/artifact/dev.ohs.fhir/fhir-engine)
[![Release](https://img.shields.io/maven-central/v/dev.ohs.fhir/fhir-engine-android?color=yellow&label=android)](https://central.sonatype.com/artifact/dev.ohs.fhir/fhir-engine-android)
[![Release](https://img.shields.io/maven-central/v/dev.ohs.fhir/fhir-engine-desktop?color=yellow&label=desktop)](https://central.sonatype.com/artifact/dev.ohs.fhir/fhir-engine-desktop)
[![Release](https://img.shields.io/maven-central/v/dev.ohs.fhir/fhir-engine-wasm-js?color=yellow&label=wasm-js)](https://central.sonatype.com/artifact/dev.ohs.fhir/fhir-engine-wasm-js)
[![Release](https://img.shields.io/maven-central/v/dev.ohs.fhir/fhir-engine-iossimulatorarm64?color=yellow&label=iossimulatorarm64)](https://central.sonatype.com/artifact/dev.ohs.fhir/fhir-engine-iossimulatorarm64)
[![Release](https://img.shields.io/maven-central/v/dev.ohs.fhir/fhir-engine-iosarm64?color=yellow&label=iosarm64)](https://central.sonatype.com/artifact/dev.ohs.fhir/fhir-engine-iosarm64)
[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)

A Kotlin Multiplatform library for building offline-capable healthcare applications using the HL7
FHIR R4 standard. It provides on-device FHIR resource persistence, a type-safe search API, and
synchronization with remote FHIR servers.

## Status

The library targets FHIR R4 (v4.0.1).

- [Migrating from android-fhir](docs/migrating-from-android-fhir.md): what stays the same and what
  changes.
- [Known issues](docs/known-issues.md): bugs, and what isn't supported yet, including per platform.
- [Ignored tests](docs/ignored-tests.md): every test skipped because of a known bug, and why.

## Supported platforms

The library's support for different
[target platforms](https://kotlinlang.org/docs/multiplatform-dsl-reference.html#targets)
is listed in the following table:

| Target platform                    | Gradle target       | Artifact suffix      | Support |
|:-----------------------------------|:--------------------|:---------------------|:--------|
| Kotlin/JVM (Desktop)               | `jvm("desktop")`    | `-desktop`           | ✅       |
| Kotlin/Wasm                        | `wasmJs`            | `-wasm-js`           | ✅       |
| Android applications and libraries | `android`           | `-android`           | ✅       |
| iOS (Apple silicon simulator)      | `iosSimulatorArm64` | `-iossimulatorarm64` | ✅       |
| iOS (device)                       | `iosArm64`          | `-iosarm64`          | ✅       |

## Demo app

The `engine-app` module is a multiplatform demo application (Android, Desktop, iOS, and Web). Run it
with:

```bash
./gradlew :engine-app:run                              # Desktop
./gradlew :engine-app:wasmJsBrowserDevelopmentRun      # Web
./gradlew :engine-app:installDebug                     # Android
```

For iOS, build the framework and run the demo from Xcode on a simulator.

For a step-by-step introduction, see the [codelab](codelabs/README.md).

## Skeleton FHIR server

The `server` module is a minimal Ktor FHIR R4 server built on top of `:engine` (JVM). Run it locally
on `http://127.0.0.1:8080` with:

```bash
./gradlew :server:run
```

See [`server/README.md`](server/README.md) for embedding it in a Ktor application, supported
endpoints, and configuration options.

## User guide

### Adding the library dependency to your project

To use the Kotlin FHIR Engine library in your project, you need to add the library dependency to your
project. To do that, first make sure to include the `mavenCentral()`[^1] repository in the
`build.gradle.kts` file in your project root.

[^1]: Early versions of this library were published under the group ID `com.google.android.fhir` and
artifact ID `engine` on [Google Maven](https://maven.google.com/web/index.html#com.google.android.fhir:engine).

```
// build.gradle.kts
repositories {
    // Other repositories such as gradlePluginPortal() and google()
    mavenCentral()
}
```

Next, follow the instructions for your specific project type.

#### Kotlin Multiplatform Projects

For Kotlin Multiplatform projects, add the dependency to the shared `commonMain` source set within
the `kotlin` block of the module's `build.gradle.kts` file (e.g., `composeApp/build.gradle.kts` or
`shared/build.gradle.kts`). This makes the library available across all platforms in your project.

```
// e.g., composeApp/build.gradle.kts or shared/build.gradle.kts
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("dev.ohs.fhir:fhir-engine:2.0.0-alpha05")
        }
    }
}
```

On iOS the app must link SQLite, even without encryption. The engine does not include SQLite on
iOS, so the app can choose SQLCipher instead, which is how encryption works on iOS. Link the system
SQLite, or SQLCipher to encrypt (see [Encryption](#encryption)). Without either, the app fails to
link with undefined `sqlite3_` symbols. Releases up to 2.0.0-alpha05 included SQLite, so apps
upgrading from them must add this.

In Xcode, add `libsqlite3.tbd` under *Frameworks, Libraries, and Embedded Content*, or add
`-lsqlite3` to *Other Linker Flags*. Apple explains linking a library in
[Link against additional frameworks and libraries](https://developer.apple.com/documentation/xcode/customizing-the-build-phases-of-a-target#Link-against-additional-frameworks-and-libraries).
A dynamic Kotlin framework is linked by Gradle, not Xcode, so
add the flag in Gradle instead:

```
kotlin {
    listOf(iosArm64(), iosSimulatorArm64()).forEach {
        it.binaries.framework {
            linkerOpts("-lsqlite3")
        }
    }
}
```

#### Android projects

For Android projects, add the dependency to the `dependencies` block in the module's
`build.gradle.kts` file (e.g., `app/build.gradle.kts`).

```
// e.g., app/build.gradle.kts
dependencies {
    implementation("dev.ohs.fhir:fhir-engine:2.0.0-alpha05")
}
```

### Persisting and searching resources

Initialize `FhirEngineProvider` once at startup, then use the `FhirEngine` instance for CRUD and
search. On Android pass the application `Context`; on other platforms pass `Unit` (the default).

```kotlin
FhirEngineProvider.init(
    FhirEngineConfiguration(
        // Optional: a remote server to sync against, and custom search parameters.
        serverConfiguration = ServerConfiguration(baseUrl = "https://hapi.fhir.org/baseR4/"),
    ),
    platformContext, // Android: applicationContext; other platforms: Unit
)

val fhirEngine = FhirEngineProvider.getInstance(platformContext)

// Create (returns the assigned ids)
val ids = fhirEngine.create(Patient(id = "patient-1"))

// Read
val patient = fhirEngine.get(ResourceType.Patient, "patient-1") as Patient

// Update / delete
fhirEngine.update(patient)
fhirEngine.delete(ResourceType.Patient, "patient-1")

// Search (an empty block matches all; add filters/sort inside the block)
val patients = fhirEngine.search<Patient> {}
```

### Encryption

Set `enableEncryption = true` to store the database encrypted with
[SQLCipher](https://www.zetetic.net/sqlcipher/). The encrypted database is `resources_encrypted.db`.

#### What each platform does

- **Android.** Works out of the box. The passphrase is derived from a key in the Android Keystore,
  the same way the android-fhir engine does it. Opening an encrypted android-fhir database is not
  yet verified.
- **iOS.** Add the [SQLCipher.swift](https://github.com/sqlcipher/SQLCipher.swift) package to the
  app target in place of `libsqlite3.tbd`, as Apple describes in
  [Adding package dependencies to your app](https://developer.apple.com/documentation/xcode/adding-package-dependencies-to-your-app).
  Build the Kotlin framework as static, so the app's link decides which SQLite the engine calls. The
  key is 32 random bytes kept in the Keychain, which only works in a signed build. If the app links
  the system SQLite instead, `FhirEngineProvider.init` throws `UnsupportedOperationException`.
- **Desktop and web.** Not supported. `FhirEngineProvider.init` throws
  `UnsupportedOperationException` rather than silently storing plaintext. See
  [Desktop and web](#desktop-and-web) for why, and what support would need.

Opening a stored database with the other setting throws `IllegalStateException`. If the key is
lost, the first database call throws `SQLiteException`, or, with
`DatabaseErrorStrategy.RECREATE_AT_OPEN`, the database is deleted and created again empty.

If the Keystore or Keychain cannot provide the key, the first database call throws
`DatabaseEncryptionException`. An `errorCode` of `TIMEOUT` means the key store is busy or locked,
so a later call can succeed. Android retries for a few seconds first. iOS throws at once, because
its Keychain stays locked until the first unlock after a reboot. `UNSUPPORTED` and `UNKNOWN` will
not clear on their own.

The key never leaves the device, so a backup restored to another device cannot be read. On Android,
exclude `resources_encrypted.db` from your app's backup rules so a restored app starts empty. On iOS
the engine already excludes it. Local changes not uploaded before the restore are lost either way.

An emptied database does not refill on the next sync. Your `DownloadWorkManager` asks only for
resources changed since the timestamps it keeps, so reset them when the database starts empty, and
leave them out of backups too, or everything older is never downloaded again.

#### Desktop and web

The engine opens its database through Room, which reaches SQLite through an androidx.sqlite
`SQLiteDriver`. Encryption needs a SQLite build with a cipher behind that driver, and a safe place
for the key. Android and iOS have both. Desktop and web have neither ready to use.

Room does not help here. No driver that androidx.sqlite ships encrypts, and neither Room's
[Kotlin Multiplatform guide](https://developer.android.com/kotlin/multiplatform/room), the
[androidx.sqlite guide](https://developer.android.com/kotlin/multiplatform/sqlite) nor the
[Room 3.0 announcement](https://android-developers.googleblog.com/2026/03/room-30-modernizing-room.html)
mentions encryption. On Android and iOS the engine puts SQLCipher behind those drivers itself.

**Desktop.** The engine uses `BundledSQLiteDriver`, which compiles a plain SQLite into its native
library. No encrypting SQLite ships as a `SQLiteDriver` for the JVM. It exists over JDBC instead,
for example [sqlite-jdbc-crypt](https://github.com/Willena/sqlite-jdbc-crypt), which is built on
[SQLite3MultipleCiphers](https://github.com/utelle/SQLite3MultipleCiphers) and can write SQLCipher
compatible files. Support would need:

1. A `SQLiteDriver` over that JDBC driver, or over a JNI binding to SQLCipher, tested against how
   Room uses connections: several at once, write-ahead logging and foreign keys.
2. A key kept in the operating system's store: the macOS Keychain, the Windows Credential Manager or
   the Linux Secret Service.
3. A native library for each desktop operating system the engine runs on.

Until then, full disk encryption (FileVault, BitLocker, LUKS) protects the database file at rest
with no change to the engine.

**Web.** Neither SQLCipher nor any other encrypting SQLite publishes a WebAssembly build ready to
use. The commercial [SQLite Encryption Extension](https://sqlite.org/wasm/doc/trunk/see.md) and
SQLite3MultipleCiphers can both be compiled into sqlite-wasm, but neither has been tested with the
origin private file system, where the engine stores its database. Support would need:

1. One of those WebAssembly builds, built and maintained by the project, with the engine's database
   worker on top.
2. A place for the key. Browsers have no secure key store, so the key would come from a passphrase
   the user types, from the server after sign-in, or wrapped by a WebCrypto key that cannot be
   exported. None of these stops script running on the same origin, so on the web, encryption
   mainly protects against someone copying the browser profile.

### Synchronizing with a FHIR server

The engine synchronises with a remote FHIR server in two phases: download changed resources from the server, then upload local changes. You wire this up by implementing `FhirSyncTask` and scheduling it with a platform-appropriate mechanism.

#### 1. Implement `FhirSyncTask`

`FhirSyncTask` defines what the sync job needs. Implement all four methods:

```kotlin
class MyFhirSyncTask : FhirSyncTask {
    override fun getFhirEngine(): FhirEngine = /* your FhirEngine instance */
    override fun getDownloadWorkManager(): DownloadWorkManager = MyDownloadWorkManager()
    override fun getConflictResolver(): ConflictResolver = AcceptLocalConflictResolver
    override fun getUploadStrategy(): UploadStrategy =
        UploadStrategy.forBundleRequest(
            methodForCreate = HttpCreateMethod.PUT,
            methodForUpdate = HttpUpdateMethod.PATCH,
            squash = true,
            bundleSize = 500,
        )
}
```

- **`getDownloadWorkManager()`** — controls what resources are requested and how responses are processed.
- **`getConflictResolver()`** — resolves conflicts between local and remote versions. Built-in options: `AcceptLocalConflictResolver` and `AcceptRemoteConflictResolver`.
- **`getUploadStrategy()`** — controls how local changes are sent to the server.

##### Supported upload strategies

[`UploadStrategy.kt`](engine/src/commonMain/kotlin/dev/ohs/fhir/engine/sync/upload/UploadStrategy.kt)
exposes two factories. All valid configurations send creates as PUT or POST and updates as PATCH.

| Configuration                                                               | Status | Notes                                                                                                                                               |
|:----------------------------------------------------------------------------|:-------|:----------------------------------------------------------------------------------------------------------------------------------------------------|
| `forBundleRequest(create=PUT\|POST, update=PATCH, squash=true, bundleSize)` | ✅      | Transaction bundles with per resource squashed patches.                                                                                             |
| `forBundleRequest(update=PUT, ...)`                                         | ❌      | Throws `NotImplementedError`.                                                                                                                       |
| `forBundleRequest(squash=false, ...)`                                       | ❌      | Throws `NotImplementedError`. Bundles require squashing.                                                                                            |
| `forIndividualRequest(create=PUT\|POST, update=PATCH, squash=true)`         | ✅      | One HTTP request per resource.                                                                                                                      |
| `forIndividualRequest(squash=false)`                                        | ❌      | Constructs but fails at sync time in [`LocalChangeFetcher.kt`](engine/src/commonMain/kotlin/dev/ohs/fhir/engine/sync/upload/LocalChangeFetcher.kt). |
| `forIndividualRequest(update=PUT, ...)`                                     | ❌      | Throws `NotImplementedError`.                                                                                                                       |

Squashed JSON Patches generated by
[`PerResourcePatchGenerator.kt`](engine/src/commonMain/kotlin/dev/ohs/fhir/engine/sync/upload/patch/PerResourcePatchGenerator.kt)
use the `add`, `replace` and `remove` operations. The `move`, `copy` and `test` operations are not
generated.

#### 2. Implement `DownloadWorkManager`

`DownloadWorkManager` drives the download phase by generating requests and processing each response:

```kotlin
class MyDownloadWorkManager : DownloadWorkManager {
    override suspend fun getNextRequest(): DownloadRequest? {
        // Return the next request, or null when all resources have been downloaded
    }

    override suspend fun getSummaryRequestUrls(): Map<ResourceType, String> {
        // Return URLs to fetch resource counts (used for progress display)
        return emptyMap()
    }

    override suspend fun processResponse(response: Resource): Collection<Resource> {
        // Extract and return resources to save from the server response
        return (response as? Bundle)?.entry?.mapNotNull { it.resource } ?: emptyList()
    }
}
```

For a timestamp-based approach that only downloads resources modified since the last sync, see `TimestampBasedDownloadWorkManagerImpl` in the demo app (`engine-app`).

#### 3. Schedule Sync

##### Android — WorkManager (built-in API)

Android has first-class support via `FhirSyncWorker` (a `CoroutineWorker` that implements `FhirSyncTask`) and the `Sync` object. Extend `FhirSyncWorker` instead of implementing `FhirSyncTask` directly:

```kotlin
class MyFhirSyncWorker(appContext: Context, workerParams: WorkerParameters) :
    FhirSyncWorker(appContext, workerParams) {

    override fun getFhirEngine() = /* your FhirEngine instance */
    override fun getDownloadWorkManager() = MyDownloadWorkManager()
    override fun getConflictResolver() = AcceptLocalConflictResolver
    override fun getUploadStrategy() = UploadStrategy.forBundleRequest(
        methodForCreate = HttpCreateMethod.PUT,
        methodForUpdate = HttpUpdateMethod.PATCH,
        squash = true,
        bundleSize = 500,
    )
}
```

Schedule it using `Sync`:

```kotlin
// One-time sync
val statusFlow = Sync.oneTimeSync<MyFhirSyncWorker>(context)
statusFlow.collect { status -> /* handle CurrentSyncJobStatus */ }

// Periodic sync every 15 minutes, requiring network connectivity
val periodicFlow = Sync.periodicSync<MyFhirSyncWorker>(
    context,
    PeriodicSyncConfiguration(
        repeat = RepeatInterval(15.minutes),
        syncConstraints = SyncConstraints(requiredNetworkType = NetworkType.CONNECTED),
    ),
)
periodicFlow.collect { status -> /* handle PeriodicSyncJobStatus */ }

// Cancel
Sync.cancelOneTimeSync<MyFhirSyncWorker>(context)
Sync.cancelPeriodicSync<MyFhirSyncWorker>(context)
```

##### iOS and Desktop

These platforms require platform-specific scheduling. Implement `FhirSyncTask` directly and invoke `runSync()` from within your scheduler. Sample implementations are provided in the demo app (`engine-app`):

- **iOS** — uses `BGProcessingTask` via [`IosBgSyncScheduler`](engine-app/src/iosMain/kotlin/dev/ohs/fhirdemo/data/IosBgSyncScheduler.kt) to run sync in the background. See also [`DemoFhirSyncTask.ios.kt`](engine-app/src/iosMain/kotlin/dev/ohs/fhirdemo/data/DemoFhirSyncTask.ios.kt). Requires `UIBackgroundModes` → `processing` in your app's `Info.plist`.
- **Desktop (JVM)** — coroutine-based foreground scheduling via [`Sync`](engine-app/src/desktopMain/kotlin/dev/ohs/fhirdemo/data/Sync.kt). See also [`DemoFhirSyncTask.desktop.kt`](engine-app/src/desktopMain/kotlin/dev/ohs/fhirdemo/data/DemoFhirSyncTask.desktop.kt). Sync only runs while the JVM process is alive; there is no OS-level background scheduling.

#### Sync Status

All scheduling paths emit a flow of status updates:

| Status                           | Description                            |
|:---------------------------------|:---------------------------------------|
| `CurrentSyncJobStatus.Enqueued`  | Job is queued, not yet started         |
| `CurrentSyncJobStatus.Running`   | Sync is in progress                    |
| `CurrentSyncJobStatus.Succeeded` | Sync completed successfully            |
| `CurrentSyncJobStatus.Failed`    | Sync failed (after configured retries) |
| `CurrentSyncJobStatus.Cancelled` | Sync was cancelled                     |

For periodic sync, `PeriodicSyncJobStatus` combines `currentSyncJobStatus` with `lastSyncJobStatus`, the terminal result of the most recently completed cycle.

#### Compressing uploads (gzip)

`NetworkConfiguration(uploadWithGzip = true)` gzips upload request bodies. It works on Android
and Desktop, where the KMP engine gzips the body itself and sends a `Content-Length` header, as
android-fhir does. iOS and js/wasmJs have no gzip encoder, so the KMP engine sends uploads
uncompressed there and logs a warning. Ktor's own encoder only works on the JVM, see
[KTOR-8198](https://youtrack.jetbrains.com/issue/KTOR-8198).

Downloads are decompressed on Android, iOS and web. On Desktop, Ktor's Java client only asks for
and decompresses gzipped responses when `uploadWithGzip` is on.

### Web (Wasm)

Persistence uses [Room](https://developer.android.com/kotlin/multiplatform/room). Web support
requires **Room 3** (`androidx.room3`), Room 2 has no Wasm target, which is why the engine uses
`androidx.room3.*` on all platforms.

Android and Desktop use the bundled native SQLite driver (`BundledSQLiteDriver` from
`sqlite-bundled`), which has no Wasm build. Android switches to SQLCipher's driver when the database
is encrypted. iOS uses `NativeSQLiteDriver` from `sqlite-framework`, which calls whatever SQLite the
app links, the system `libsqlite3.tbd` or SQLCipher. See [Encryption](#encryption). On Wasm the
database instead uses `WebWorkerSQLiteDriver`,
backed by a SQLite-WASM Web Worker running in an
[OPFS](https://developer.mozilla.org/en-US/docs/Web/API/File_System_API/Origin_private_file_system)-persisted
Web Worker (`engine/src/webMain/npm/sqlite-wasm-worker/worker.js`, npm dependency
`@sqlite.org/sqlite-wasm`). `createSqliteWasmDriver()`
(`engine/src/webMain/kotlin/dev/ohs/fhir/engine/wasm/worker/SqliteWasmWorker.kt`) wires that worker to
`WebWorkerSQLiteDriver`, which the engine's Wasm `DatabaseBuilder` uses via `.setDriver()`.

SQLite-WASM and OPFS need `SharedArrayBuffer`, which requires a
[cross-origin-isolated](https://web.dev/articles/coop-coep) page. The demo app sets the required
`COOP`/`COEP` headers in `engine-app/webpack.config.d/coop-coep.js`.

#### Required workaround for consumers targeting `js`/`wasmJs`

`sqlite-wasm-worker` is a **local** npm module, not a published one, so Gradle can't propagate it to
projects that depend on `fhir-engine` from Maven (unlike `@sqlite.org/sqlite-wasm`, a real npm
package, which does propagate automatically). Without this workaround, apps that depend on
`fhir-engine` will hit `Module not found: Error: Can't resolve 'sqlite-wasm-worker/worker.js'` when
building for `js` or `wasmJs`.

**Fix:** copy the worker module into your own project and declare a matching local npm dependency,
so your build resolves the same specifier the engine's compiled code looks for. The demo app
(`engine-app`) has this workaround wired up as a working, copy-pasteable reference — see
[`engine-app/src/webMain/npm/sqlite-wasm-worker/`](https://github.com/ohs-foundation/kotlin-fhir-engine/tree/main/engine-app/src/webMain/npm/sqlite-wasm-worker)
and the `webMain.dependencies` block in
[`engine-app/build.gradle.kts`](https://github.com/ohs-foundation/kotlin-fhir-engine/blob/main/engine-app/build.gradle.kts).

1. Copy
   [`package.json`](https://github.com/ohs-foundation/kotlin-fhir-engine/blob/main/engine-app/src/webMain/npm/sqlite-wasm-worker/package.json)
   and
   [`worker.js`](https://github.com/ohs-foundation/kotlin-fhir-engine/blob/main/engine-app/src/webMain/npm/sqlite-wasm-worker/worker.js)
   into your project, e.g. `app/src/webMain/npm/sqlite-wasm-worker/`.
   Copy `worker.js` again when you upgrade the engine, because fixes to it do not reach your copy.
2. Declare a matching npm dependency on the source set that compiles for your `js`/`wasmJs` targets
   (Kotlin's default hierarchy template groups both under `webMain` once both targets are declared):

   ```kotlin
   // e.g. app/build.gradle.kts
   kotlin {
     sourceSets {
       webMain.dependencies {
         implementation(
           npm(
             "sqlite-wasm-worker",
             layout.projectDirectory.dir("src/webMain/npm/sqlite-wasm-worker").asFile,
           ),
         )
       }
     }
   }
   ```
3. Copy
   [`engine-app/webpack.config.d/coop-coep.js`](https://github.com/ohs-foundation/kotlin-fhir-engine/blob/main/engine-app/webpack.config.d/coop-coep.js)
   into your own project's `webpack.config.d/` directory. Every Kotlin/JS module builds its own
   webpack config, so this doesn't propagate from `:engine` — without it, `sqlite3.oo1.OpfsDb` is
   unavailable and every database operation fails. This only covers your local dev server; your
   production host/CDN must also send the same `Cross-Origin-Opener-Policy: same-origin` and
   `Cross-Origin-Embedder-Policy: require-corp` headers.

This is temporary. AndroidX's own
[Room 3 release notes](https://developer.android.com/jetpack/androidx/releases/room3) note that
`WebWorkerSQLiteDriver` doesn't yet ship a default worker and that "a future version of the Web
driver might contain a default worker published in NPM, making the web setup simpler." Once that
ships, this workaround — and the local `sqlite-wasm-worker` module in `:engine` itself — will no
longer be necessary.

## Developer guide

### Running the iOS tests

The iOS tests run twice, once against each SQLite an app can link. Both need Xcode.

```bash
./gradlew :engine:iosSimulatorArm64Test            # with SQLCipher, downloaded on first run
./gradlew :engine:iosSimulatorArm64SystemSqliteTest  # with the system SQLite
```

Encryption tests run only with SQLCipher. With the system SQLite they return early.

### Publishing

To publish a new release, first update `mavenVersion` in `gradle.properties` to the new version. Then
follow one of the methods below.

#### Maven Local

To publish artifacts to your local Maven repository (`~/.m2/repository`) for local development and
testing, run:

```bash
./gradlew :engine:publishToMavenLocal
```

#### Maven Central

Publishing to Maven Central requires two sets of credentials:

1. Maven Central credentials: your Sonatype portal username and password tokens.
2. GPG signing: a GPG key and its passphrase, used to sign all published artifacts.

See the
[Kotlin Multiplatform Publishing Guide](https://kotlinlang.org/docs/multiplatform/multiplatform-publish-libraries-to-maven.html)
and the
[Maven Central Publishing Guide](https://central.sonatype.org/publish/publish-portal-guide/) for
more information on how to set up these credentials.

##### Publishing to Maven Central manually

For manual publishing, store the credentials in the global `~/.gradle/gradle.properties` in your
environment (not the project's `gradle.properties`) so they are never committed to the repository:

```properties
# Maven Central Credentials
mavenCentralUsername=YOUR_USERNAME_TOKEN
mavenCentralPassword=YOUR_PASSWORD_TOKEN

# GPG Signing (file-based)
signing.keyId=YOUR_KEY_ID
signing.password=YOUR_KEY_PASSWORD
signing.secretKeyRingFile=/path/to/secring.gpg
```

Then run:

```bash
./gradlew :engine:publishToMavenCentral
```

##### Publishing to Maven Central using GitHub Actions

The project includes a GitHub Actions [workflow](.github/workflows/publish.yml) that publishes to
Maven Central when a new GitHub release (or pre-release) is created.

The workflow requires the following GitHub organization or repository secrets (already set up):

| Secret                   | Description                                                                           |
|:-------------------------|:--------------------------------------------------------------------------------------|
| `MAVEN_CENTRAL_USERNAME` | Same as `mavenCentralUsername`                                                        |
| `MAVEN_CENTRAL_PASSWORD` | Same as `mavenCentralPassword`                                                        |
| `GPG_KEY_CONTENTS`       | Needs to be exported using the command `gpg --armor --export-secret-keys YOUR_KEY_ID` |
| `SIGNING_PASSWORD`       | Same as `signing.password`                                                            |

## License

Licensed under the Apache License, Version 2.0.

## Benchmarking

CRUD, Search DSL and sync benchmarks across all targets live in [`benchmarks/`](benchmarks/).
See [docs/benchmarking.md](docs/benchmarking.md). They are run manually and are not part of CI.
