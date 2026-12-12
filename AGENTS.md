# AGENTS.md — Fetch (Android download manager library)

Guidance for AI coding agents (Claude Code, Codex, Cursor, etc.) and new contributors.
Read this before changing code. `README.md` is the end-user guide; this file covers how the code is built and how it fits together.

## What this is

Fetch is a file download manager library for Android, written in Kotlin. It supports pause/resume, priority queues,
concurrency limits, parallel (multi-connection) downloads, groups, notifications, network-type rules, auto-retry, and a
local peer-to-peer file server. It is published through JitPack under `com.github.tonyofrancis`.

- Default branch: `v3.1` (AndroidX line; `v3.0x` is the older 3.4.x line). Current `library_version` is `3.5.2` (code `87`) in `versions.gradle`.
- Package roots: `com.tonyodev.fetch2*`, `com.tonyodev.fetchmigrator`, `com.tonyodev.fetchapp` (sample).
- License: Apache 2.0.

## Repository layout

```
settings.gradle        # includes all 7 modules
build.gradle           # root buildscript (AGP, Kotlin, KSP classpath)
versions.gradle        # SINGLE SOURCE OF TRUTH for every version (SDKs, deps, library_version)
library_module.gradle  # shared android {} config, test deps and publishing for every library module
publish_config.gradle  # maven-publish block (applied by library_module.gradle)
build-and-release.sh   # clean, assembleRelease, publish each library module
CHANGELOG              # plain text, newest entry first
fetch2core/            # Base types shared by everything (no Android-DB deps)
fetch2/                # The main library: Fetch API, Room DB, download engine
fetch2okhttp/          # OkHttpDownloader, an alternative Downloader on OkHttp 5
fetch2rx/              # RxFetch: RxJava2 wrapper around Fetch
fetch2fileserver/      # FetchFileServer: serves local files to other Fetch clients over TCP
fetchmigrator/         # Migrates Fetch v1 SQLite data into Fetch v2
sampleApp/             # Demo app (mostly Java) using all modules
```

### Module dependency graph

```
fetch2core  <──  fetch2  <──  fetch2rx
     ^             ^    <──  fetchmigrator
     |             |
     ├── fetch2okhttp
     └── fetch2fileserver
sampleApp ──> fetch2, fetch2okhttp, fetch2rx, fetch2fileserver, fetchmigrator
```

Modules depend on each other with `api project(':…')`, so their types leak transitively on purpose. Put a shared type in
`fetch2core` if `fetch2okhttp` or `fetch2fileserver` needs it. Those modules must not depend on `fetch2`.

### Source layout

Kotlin code lives in `src/main/java/` (`.kt` files inside `java/`). Keep new files in
`src/main/java/com/tonyodev/<module>/…` to match. Unit tests live in `src/test/java/…`.

## Build, test, release

Requirements: JDK 17 or newer (Android Studio's bundled JBR works:
`export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"` on macOS) and an Android SDK. Create
`local.properties` with `sdk.dir=…` (it is gitignored). AGP downloads missing SDK platforms itself.

| Task | Command |
|---|---|
| Build everything | `./gradlew assembleDebug` |
| Build one module | `./gradlew :fetch2:assembleDebug` |
| Unit tests (JVM + Robolectric, no device) | `./gradlew testDebugUnitTest` |
| One test class | `./gradlew :fetch2:testDebugUnitTest --tests '*DownloadEngineTest*'` |
| Instrumented tests (needs device/emulator) | `./gradlew :fetch2:connectedAndroidTest` |
| Run the sample app | `./gradlew :sampleApp:installDebug` |
| Publish to local Maven | `./gradlew :fetch2:publishToMavenLocal` (repeat per module) |
| Full release | `./build-and-release.sh` |

Toolchain (from `versions.gradle`): Gradle 9.9.3, AGP 9.5.3 with **built-in Kotlin** (do not apply
`kotlin-android`; there is no `kotlinOptions` block), Kotlin 2.4.21, KSP 2.3.14, Room 2.8.5, androidx.core 1.18.0,
OkHttp 5.4.0, RxJava 2.2.21, minSdk 23, compile/target SDK 36, Java/JVM target 17. Lint `abortOnError false`.

**When bumping any version, edit `versions.gradle` only.** Library modules apply `library_module.gradle`, which reads it.
Check a new dependency's AAR `minCompileSdk` before bumping: androidx.core 1.19+ and OkHttp 5.5+ require compileSdk 37,
and because these are `api` dependencies that requirement passes on to every app using Fetch.
For a release, bump `library_version` and `library_version_code` together, then add a `CHANGELOG` entry at the top and
update the version in `README.md`.

## Architecture of `fetch2`

### Entry points

- `Fetch` (`fetch2/.../Fetch.kt`): the public interface, about 1,000 lines of API docs. Companion `Fetch.Impl` provides
  `getInstance(FetchConfiguration)`, `setDefaultInstanceConfiguration(...)` and `getDefaultInstance()`.
- `FetchConfiguration` (`FetchConfiguration.kt`): immutable config built with `FetchConfiguration.Builder`. Every knob
  has a default in `util/Defaults.kt` (for example `DEFAULT_CONCURRENT_LIMIT = 1` and namespace `"LibGlobalFetchLib"`).
- `Request` → persisted as `DownloadInfo` (Room entity) → exposed to callers as the read-only `Download` interface.
  Download id = `getUniqueId(url, file)` (in `fetch2core/FetchCoreUtils.kt`), so the same url+file pair always gives
  the same id.

### Request flow (enqueue → bytes on disk)

```
App thread
  Fetch (FetchImpl)               validates, posts work; callbacks come back on main thread via uiHandler
     │ handlerWrapper.post { }    ← one background HandlerThread per *namespace*
     ▼
  FetchHandlerImpl                business logic: enqueue/pause/resume/cancel/delete/retry, DB writes
     ├── FetchDatabaseManagerWrapper → FetchDatabaseManagerImpl → Room DownloadDatabase (table "requests")
     └── PriorityListProcessorImpl   polling loop on the namespace handler with backoff
            │ picks QUEUED downloads by Priority / PrioritySort, checks NetworkType
            ▼
         DownloadManagerImpl      ExecutorService sized to concurrentLimit; picks a FileDownloader per request
            ├── SequentialFileDownloaderImpl  single connection
            └── ParallelFileDownloaderImpl    N slices into temp files, then merged (FileSlice/DownloadBlock)
                   │
                   ▼
              Downloader<T,R> (fetch2core)    HTTP transport: HttpUrlConnectionDownloader (default),
                                              OkHttpDownloader, or FetchFileServerDownloader (fetchlocal://)
  Progress/status ──> FileDownloaderDelegate → DownloadInfoUpdater (DB) + ListenerCoordinator.mainListener
                    → fan-out to FetchListener / FetchGroupListener / FetchObserver on the UI handler
                    → FetchNotificationManager (optional)
```

The `Downloader` decides sequential vs parallel through `getRequestFileDownloaderType(...)`. Parallel slice temp files
go in `StorageResolver.getDirectoryForFileDownloaderTypeParallel(...)`.

### Namespaces and shared state (important)

`fetch/FetchModulesBuilder.kt` is the composition root (manual dependency injection, no DI framework). It keeps one
`Holder` per namespace with everything that must be shared: `HandlerWrapper` (the background thread), the database
wrapper, `DownloadProvider`, `GroupInfoProvider`, `ListenerCoordinator`, `NetworkInfoProvider`, the
`DownloadManagerCoordinator`, **and the `DownloadManager` and `PriorityListProcessor`** (one queue and one concurrent
limit per namespace). Only the `FetchHandler` is per instance. Usage is counted on the `HandlerWrapper`;
`removeNamespaceInstanceReference` tears the holder down when the last instance closes, re-queueing any running
downloads first.

Consequences:
- The queue's settings (concurrent limit, downloaders, network type, priority sort) come from the **first**
  configuration used for the namespace. Later instances share that queue.
- `FetchHandlerImpl.close()` must not stop the shared queue or download manager; teardown happens in the builder.
- Listener registration is deduplicated by identity in `ListenerCoordinator`, and every posted callback re-checks
  `isRegistered` on the main thread. Notification managers are reference counted there too.
- If you add a long-lived per-namespace component, put it in `Holder` and release it in
  `removeNamespaceInstanceReference`, or you will leak threads, callbacks or database connections.

### Threading rules

- Public `Fetch` methods are async. They post onto the namespace `HandlerWrapper` thread and deliver results through
  `Func`/`Func2` callbacks on the **main thread** (`FetchModulesBuilder.mainUIHandler`).
- `FetchHandlerImpl` and the database must only be touched from the namespace handler thread.
- Actual byte transfer runs on `DownloadManagerImpl`'s executor threads. Parallel downloads add their own executor per
  download.
- `FetchImpl` methods guard with `synchronized(lock)` + `throwExceptionIfClosed()`. Copy that pattern in new API methods.

### Key packages in `fetch2`

| Package / file | Responsibility |
|---|---|
| `Fetch.kt`, `fetch/FetchImpl.kt` | Public API and its async implementation |
| `fetch/FetchHandler*.kt` | Core operations run on the background thread |
| `fetch/ListenerCoordinator.kt` | Listener registry and fan-out, group listeners, notification hooks |
| `fetch/LiveSettings.kt` | Per-namespace runtime flags (for example first-run DB sanitize) |
| `database/` | Room `DownloadDatabase` (version **8**), `DownloadDao`, `DownloadInfo`, `Converter`, manager + wrapper |
| `database/migration/` | `MigrationOneToTwo` … `MigrationSevenToEight` |
| `downloader/` | `DownloadManager*`, `FileDownloader`, sequential and parallel implementations |
| `helper/` | `PriorityListProcessor*` (scheduler), `DownloadInfoUpdater`, `FileDownloaderDelegate` |
| `provider/` | `DownloadProvider`, `GroupInfoProvider`, `NetworkInfoProvider` (ConnectivityManager callbacks) |
| `util/` | `Defaults.kt`, `FetchUtils.kt`, notification utils, `Request`↔`DownloadInfo` converters |
| `DefaultFetchNotificationManager.kt` | Optional notifications with pause/resume/cancel/retry actions (`FetchIntent`) |
| `Status`, `Error`, `Priority`, `NetworkType`, `EnqueueAction`, `PrioritySort` | Public enums. **Int values are persisted in the DB.** |

### `fetch2core` highlights

`Downloader` (transport SPI), `StorageResolver`/`DefaultStorageResolver` (supports `content://` URIs), `Extras`/
`MutableExtras`, `Func`/`Func2` callbacks, `FetchObserver` + `Reason`, `Logger`/`FetchLogger`, `HandlerWrapper`,
`InterruptMonitor`, `FileSlice`/`DownloadBlock`, and `server/` (the wire protocol shared with `fetch2fileserver`:
`FileRequest`, `FileResponse`, `FileResourceTransporter`).

### Other modules

- **fetch2okhttp**: `OkHttpDownloader` implements `Downloader<OkHttpClient, Request>`. Enable it with
  `FetchConfiguration.Builder.setHttpDownloader(OkHttpDownloader(...))`.
- **fetch2rx**: `RxFetch` mirrors the `Fetch` API, returning `Convertible<T>` (`.flowable` / `.single`). When you add a
  method to `Fetch`, add the matching method to `RxFetch`/`RxFetchImpl` too.
- **fetch2fileserver**: `FetchFileServer` is a socket server with its own Room DB (`FileResourceInfoDatabase`) of
  shareable `FileResource`s, plus an authenticator and delegate. Clients download through `FetchFileServerDownloader`
  (in `fetch2`) with `fetchlocal://host:port/<id or name>` URLs, built by `FetchFileServerUriBuilder`.
- **fetchmigrator**: `FetchMigrator` reads Fetch v1's SQLite DB (`fetch1/DatabaseHelper`) and converts rows into v2
  `DownloadInfo`. This is legacy code that rarely needs changes.
- **sampleApp**: Java activities, one per feature: single download, list, game-files group, file server, fragment
  progress, multi-enqueue failure. `App.java` sets the default `Fetch` and `RxFetch` configuration
  (`HttpUrlConnectionDownloader` in PARALLEL mode, concurrent limit 3, retry on network gain).

## Conventions and gotchas

- **Persisted enums.** `Status`, `Error`, `Priority`, `NetworkType`, `EnqueueAction` are stored as their `value` ints
  (see `database/Converter.kt`). Never renumber or reorder them. Only append new values with new ints.
- **Schema changes.** If you change `DownloadInfo` columns, bump `DATABASE_VERSION` in `DownloadDatabase.kt`, add a
  `MigrationNToN+1` in `database/migration/`, and register it in `DownloadDatabase.getMigrations()`. Column names come
  from the `COLUMN_*` constants. `exportSchema = false`, so there are no JSON schemas to update.
- **Public API is consumed via JitPack.** Treat anything in `com.tonyodev.fetch2` root, `fetch2core`, and `fetch2rx`
  as public. Prefer adding overloads or defaulted parameters to changing signatures, and call out breaking changes in
  `CHANGELOG`.
- **Java callers exist.** The sample app is Java, so new Kotlin API should stay Java-friendly: use `@JvmStatic` on companion
  factories (as the enums' `valueOf(Int)` do), Java-callable companions (`Fetch.Impl`, `RxFetch.Impl`), and `Func<T>` callbacks instead of Kotlin lambdas in public signatures.
- **Callbacks** must reach the caller on `uiHandler`, and an error path must call `func2` with an `Error`
  (`getErrorFromMessage(e.message)`). Don't silently swallow failures in new code.
- **Network handling** on Android 14+ uses `ConnectivityManager.registerNetworkCallback`. The broadcast receiver path
  is only a pre-Lollipop fallback (the 3.4.x changes removed the reliance on it). Don't reintroduce broadcast
  receivers for network changes.
- **Style.** Kotlin, 4-space indent, explicit `synchronized(lock)` blocks, `Any()` lock objects, `logger.d/e` through the
  injected `Logger`. Only `FetchLogger` should call `android.util.Log` directly (`OkHttpDownloader` currently does
  too, which is a leftover).
- Keep `proguard-rules.pro` in mind if you add reflection. Release builds have `minifyEnabled false`, but consumers may
  minify.

## Testing

Run `./gradlew testDebugUnitTest` before proposing any change. It needs no device and finishes in about a minute.

- **Unit tests** (`src/test/java`) run on the JVM with Robolectric. Most of them drive a *real* Fetch instance against a
  local HTTP server, so they exercise the whole engine:
  - `fetch2/src/test/.../FetchTestHarness.kt` starts a real `Fetch` in its own namespace with a fake network.
    `awaitMain { condition }` pumps the main looper **and advances Robolectric's clock**. Background code uses
    `postDelayed` (the priority queue ticks every 500 ms), so plain `idle()` never runs it.
  - `TestServers.kt` has `ContentDispatcher` for MockWebServer: correct 206 range responses, a "server ignores Range"
    mode, and optional throttling to catch a download mid-flight.
  - `FileServerEndToEndTest` runs a real `FetchFileServer` and downloads from it over `fetchlocal://`.
  - Room refuses queries on the main thread, which is where Robolectric tests run. Wrap direct database calls in
    `onBackground { }` from `TestHelpers.kt`.
  - Robolectric's default network has no capabilities, so Fetch thinks it's offline. The harness sets an INTERNET-capable
    Wi-Fi network; pass `validated = false` to simulate LAN-only Wi-Fi.
- **Regression tests carry a `/** Regression: ... */` comment.** When fixing a bug, write the test first and check that it
  fails on the old code.
- **Instrumented tests** (`fetch2/src/androidTest`) are older and need an emulator or device. They compile
  (`./gradlew assembleDebugAndroidTest`) but are not part of the normal check.

## Known stale or odd things (verify before relying on them)

- CI is the GitHub Actions workflow `.github/workflows/ci.yml`: it builds every module, runs the unit tests and
  compiles the instrumented tests on JDK 21. It does not run instrumented tests (no emulator). `.travis.yml` is a
  stale leftover that targets an old SDK/emulator matrix.
- The parallel downloader learns the file size from a `bytes=0-0` request (HTTP) but sends FetchFileServer an
  open-ended range: the file server's `rangeEnd` is exclusive and its length is the bytes it sends.
- minSdk is 23: check new JDK APIs against it (`./gradlew :fetch2core:lintDebug`, issue `NewApi`). For example
  use `android.util.Base64`, not `java.util.Base64` (API 26).
- Slice ranges: `FileSlice.endBytes` is exclusive. HTTP requests send `endBytes - 1` (HTTP `Range` ends are inclusive),
  and `FetchFileServerDownloader` adds the 1 back, because FetchFileServer's `rangeEnd` is exclusive. The bytes on
  the wire to the file server are the same as in older versions, so old servers and clients still agree. Change
  both sides together or neither.
- `Error` enum values carry mutable `throwable` / `httpResponse` fields. They are shared singletons, so concurrent
  failures can overwrite each other's throwable. Don't rely on them for anything but logging.
- Renaming a completed download goes through `StorageResolver.renameFileAndGetNewPath`, not `renameFile`: SAF
  providers choose the new document uri, so the download's id and file are rebuilt from the returned value.
  Custom resolvers that only implement `renameFile` still work through the interface default.
- Both file downloaders write through `downloader/DownloadDestination`. It decides whether saved bytes can be
  resumed, stages output in the temp folder (`<id>.output.data`) when the real output cannot keep or trim
  existing bytes, and publishes it in `finish()`. Don't empty the temp folder for an id while a download is
  running; use `clearSavedSlices` for slice bookkeeping. Resume requests carry the saved strong ETag as
  `If-Range` (`getRequestForDownload`).
- Instrumented tests in `fetch2/src/androidTest/.../DownloadRegressionTest.kt` cover SAF documents and custom
  storage for that code. They need a device; the unit suite only covers it through `ResumeCompatibilityTest`.
- `FileDownloaderDelegate` does every "not interrupted? then write" step under a lock, and setting `interrupted`
  takes the same lock. That is what lets pause/cancel write PAUSED/CANCELLED right after interrupting a worker
  without the worker overwriting it. Keep new delegate writes inside `ifNotInterrupted { }`.
- `DefaultFetchNotificationManager` must not call overridable members from its constructor. Fetch registers the
  receiver when an instance starts using the manager, and channels are created before the first notification.
  It skips re-posting group siblings whose content hasn't changed (but refreshes them before their timeout).

## Quick "where do I change X?"

| Goal | Start here |
|---|---|
| New public operation | `Fetch.kt` → `FetchImpl.kt` → `FetchHandler(Impl).kt` → `RxFetch(Impl).kt` |
| New config option | `FetchConfiguration.kt` (+ Builder) → `Defaults.kt` → wire through `FetchModulesBuilder.Modules` |
| Scheduling / priority / backoff | `helper/PriorityListProcessorImpl.kt` |
| Concurrency, choosing sequential vs parallel | `downloader/DownloadManagerImpl.kt` |
| Byte transfer, resume, slices | `downloader/SequentialFileDownloaderImpl.kt`, `ParallelFileDownloaderImpl.kt` |
| HTTP behaviour (headers, HEAD, hashes) | `HttpUrlConnectionDownloader.kt` / `fetch2okhttp/OkHttpDownloader.kt` / `fetch2core/Downloader.kt` |
| File paths, SAF / `content://` | `fetch2core/StorageResolver.kt`, `DefaultStorageResolver.kt`, `StorageResolverHelper.kt` |
| Listener events / groups | `fetch/ListenerCoordinator.kt`, `FetchGroup*.kt`, `provider/GroupInfoProvider.kt` |
| Notifications | `DefaultFetchNotificationManager.kt`, `FetchNotificationManager.kt`, `util/NotificationUtils.kt` |
| Network connectivity | `provider/NetworkInfoProvider.kt` |
| DB schema | `database/DownloadInfo.kt`, `DownloadDatabase.kt`, `database/migration/` |
