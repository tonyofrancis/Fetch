# AGENTS.md — Fetch (Android download manager library)

Guidance for AI coding agents (Claude Code, Codex, Cursor, etc.) and new contributors.
Read this before changing code. `README.md` is the end-user guide; this file covers how the code is built and how it fits together.

## What this is

Fetch is a file download manager library for Android, written in Kotlin. It supports pause/resume, priority queues,
concurrency limits, parallel (multi-connection) downloads, groups, notifications, network-type rules, auto-retry, and a
local peer-to-peer file server. It is published through JitPack under `com.github.tonyofrancis`.

- Default branch: `v3.0x` (AndroidX line). Current `library_version` is `3.4.0` (code `84`) in `versions.gradle`.
- Package roots: `com.tonyodev.fetch2*`, `com.tonyodev.fetchmigrator`, `com.tonyodev.fetchapp` (sample).
- License: Apache 2.0.

## Repository layout

```
settings.gradle        # includes all 7 modules
build.gradle           # root buildscript (AGP, Kotlin, KSP classpath)
versions.gradle        # SINGLE SOURCE OF TRUTH for every version (SDKs, deps, library_version)
publish_config.gradle  # maven-publish block applied by every library module
build-and-release.sh   # clean, assembleRelease, publish each library module
CHANGELOG              # plain text, newest entry first
fetch2core/            # Base types shared by everything (no Android-DB deps)
fetch2/                # The main library: Fetch API, Room DB, download engine
fetch2okhttp/          # OkHttpDownloader, an alternative Downloader on OkHttp 4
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

### Source-set quirk

Every library module adds `src/main/kotlin` to its source sets, but the real code lives in `src/main/java/` (`.kt` files
inside `java/`). Keep new files in `src/main/java/com/tonyodev/<module>/…` to match.

## Build, test, release

Requirements: JDK 17, Android SDK with platform 35 / build-tools 35.0.0. Create `local.properties` with `sdk.dir=…`
(it is gitignored).

| Task | Command |
|---|---|
| Build everything | `./gradlew assemble` |
| Build one module | `./gradlew :fetch2:assembleDebug` |
| JVM unit tests | `./gradlew test` (there are almost none, see below) |
| Instrumented tests (needs device/emulator) | `./gradlew :fetch2:connectedAndroidTest` |
| Run the sample app | `./gradlew :sampleApp:installDebug` |
| Publish to local Maven | `./gradlew :fetch2:publishToMavenLocal` (repeat per module) |
| Full release | `./build-and-release.sh` |

Toolchain (from `versions.gradle`): AGP 8.7.2, Kotlin 2.1.0, KSP 2.1.0-1.0.29, Room 2.6.1, OkHttp 4.12.0,
RxJava 2.2.21, minSdk 21, compile/target SDK 35. Java/JVM target 17. Lint `abortOnError false` everywhere.

**When bumping any version, edit `versions.gradle` only.** Each module's own `buildscript {}` block re-applies it, so it
stays in sync. For a release, bump `library_version` and `library_version_code` together, then add a `CHANGELOG` entry
at the top.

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

`fetch/FetchModulesBuilder.kt` is the composition root (manual dependency injection, no DI framework). It keeps a
per-namespace `Holder` that caches `HandlerWrapper`, DB wrapper, `DownloadProvider`, `GroupInfoProvider`,
`DownloadManagerCoordinator` and `ListenerCoordinator`. Several `Fetch` instances with the same namespace share all of
this, counted by `HandlerWrapper`'s usage counter. `removeNamespaceInstanceReference` tears it down when the count
reaches 0 (on `Fetch.close()`). Each namespace gets its own DB file and its own background thread.

If you add a long-lived per-namespace component, register it in `Holder` and release it in
`removeNamespaceInstanceReference`, or you will leak threads, receivers or DB connections.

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
| `database/` | Room `DownloadDatabase` (version **7**), `DownloadDao`, `DownloadInfo`, `Converter`, manager + wrapper |
| `database/migration/` | `MigrationOneToTwo` … `MigrationSixToSeven` |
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

## Testing reality

- `fetch2` has only **instrumented** tests (`fetch2/src/androidTest/java/...`): DB, DownloadManager, DownloadProvider,
  FetchBuilder, FetchHandler and PriorityIterator tests. They need an emulator or device.
- `fetch2fileserver` and `sampleApp` have placeholder `Example*Test`s only. `fetch2core`, `fetch2okhttp`, `fetch2rx` and
  `fetchmigrator` have no tests.
- For pure logic (ID generation, converters, `FetchCoreUtils`, slice math) add JVM tests under `src/test/java/` with
  JUnit 4 (`testImplementation junit` is already declared). Prefer that over instrumented tests where possible.
- Minimum check before proposing a change: `./gradlew assemble test`. Then run the sample app's relevant screen if the
  change touches the download engine.

## Known stale or odd things (verify before relying on them)

- `.travis.yml` targets an old SDK/emulator matrix and Travis CI is likely inactive. There is no GitHub Actions workflow.
- `jitpack.yml` runs `./scripts/prepareJitpackEnvironment.sh`, but there is **no `scripts/` directory** in the repo.
- `CHANGELOG`'s top entry is "Androidx version 3.4.1", while `versions.gradle` still says `library_version = '3.4.0'`.
- `FetchImpl.enqueueBatch` catches exceptions but never delivers the error to the caller.
- `DownloadManagerImpl.concurrentLimit`'s setter logs "changed from X to Y" after assigning, so both numbers are the new
  value.
- `android.enableJetifier=true` is still set in `gradle.properties`, even though nothing depends on the old support
  library any more.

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
