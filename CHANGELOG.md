# Changelog

## 0.4.0 / 2026-12-29

`abortUploads()` now also works before the uploads have started. This release needs `com.transloadit.sdk:transloadit:2.4.0`.

**Fixed**

- `abortUploads()` now also works right after `saveAsync()`. Before, it had no effect until the `Future` was done, and the uploads started anyway.
- After `abortUploads()`, an upload that was still waiting is no longer started.
- If files are missing after `abortUploads()` or a failed upload, the SDK closes the connection for events. Before, it stayed open until the server gave up.
- If `saveAsync()` fails because a file can't be opened, it closes the other files. Before, the next `saveAsync()` uploaded these files again, even if you had removed them from the Assembly.

**Please check in your code**

- If you abort before the SDK has begun to create the Assembly, no Assembly is created. The `Future` fails, and `onUploadFailed` is called with the error "Uploads aborted".
- If you abort later, `onAssemblyStatusUpdateFailed` is called with the same error. The Assembly itself is not cancelled.
- With `saveAsync(false)`, the files are sent while the Assembly is created, and can't be aborted any more once this has begun.

## 0.3.0 / 2026-12-28

File uploads now continue reliably after a broken connection. This release needs `com.transloadit.sdk:transloadit:2.3.0`.

**Fixed**

- After a broken connection, an upload continues where the server stopped. Before, it could fail although the SDK tried again.
- Adding the same file to a second Assembly no longer continues the upload of the first one. Before, the second Assembly did not get its file.
- If a file changes while its upload is paused or interrupted, the upload stops with an error instead of mixing old and new content. The SDK compares the size and the modification time.
- Pausing or resuming while another upload finishes no longer fails.
- `abortUploads()` no longer crashes before the uploads have started. It has no effect then: call it once the `Future` of `saveAsync()` is done.

**Please check in your code**

- `resumeUploadsSafely()` returns before the uploads really continue. `true` means that resuming has started. Later errors go to `onAssemblyStatusUpdateFailed`. The same goes for `resumeUploads()`, which no longer throws them. If you call `save()` instead of `saveAsync()`, only a listener set with `setAssemblyListener()` gets these errors.
- The reported progress can go down after a broken connection, because the server may have received less than was sent.
- Uploads started with an older version start from the beginning after the update.
- Uploads from an `InputStream` can't be read again. If the connection breaks while sending, they fail with a clear error. Use `addFile(File, name)` where you can.
- If you use your own `TusURLStore`: several threads can call it, `remove()` is called after a successful upload, and the keys look different.

**Also new**

- Uploads and live updates now send the name and version of the SDK, like all other requests.

## 0.2.2 / 2026-12-28

- This release needs `com.transloadit.sdk:transloadit:2.2.5`.
- IDs are now escaped in request addresses. An empty ID, `.` and `..` throw a `LocalOperationException`. Pass IDs unescaped.
- Assembly URLs must point to an Assembly at the Transloadit API or the configured host. Others throw a `LocalOperationException` before a request is sent. `AndroidTransloadit#getAssemblyByUrl()` still accepts a path on the configured host.

## 0.2.1 / 2026-10-02

- Fixed the published POM, which declared no dependencies. Apps no longer have to add the Java SDK, the tus clients, and WorkManager by hand ([#23](https://github.com/transloadit/android-sdk/issues/23)).
- Assembly status polling now reads the returned `assembly_ssl_url` directly instead of asking the `SignatureProvider` to sign it, so a backend that only signs Assembly creation works with `waitForCompletion(true)`.
- WorkManager uploads succeed right away when the Assembly has already completed, and fail right away for aborted, canceled, or errored Assemblies instead of retrying. Failed work keeps the available Assembly identifiers in its output.
- The README's WorkManager example now uses a signing endpoint instead of the Auth Secret, and signing is documented as available since Java SDK 2.1.0.

## 0.2.0 / 2025-10-28

Below 1.0 SemVer allows us to make breaking changes, and we have shipped a number of them in this release, please review carefully.

- **Breaking:** Removed dependency on the Java SDK's deprecated `AsyncAssembly` API and introduced a new `AndroidAssembly` wrapper built on the modern SSE-based workflow
- **Breaking:** SharedPreferences backing resumable uploads now uses `transloadit_android_sdk_urls` (previously typo’d `tansloadit_android_sdk_urls`). Existing persisted tus entries will need manual migration if backward compatibility is required.
- **Breaking:** Building the SDK now requires JDK 17+. Published AARs still target Java 11 bytecode so consuming apps can desugar on older toolchains.
- Upgrade dependency to `com.transloadit.sdk:transloadit:2.2.4` to align with the latest Java SDK release and pick up the simplified SSE handling.
- Keep the Android Docker and CI parity harness aligned with the Java SDK release that ships the stabilized SSE behaviour, ensuring both suites exercise the same SSE fixtures.
- Default `AndroidAssembly` callbacks to the Android main thread and add opt-in APIs for background/custom executors.
- Added `pauseUploadsSafely`/`resumeUploadsSafely` helpers and an optional WorkManager integration (`AndroidAssemblyWorkConfig` + `AndroidAssemblyUploadWorker`) to persist resumable uploads in the background.
- Added a runnable Kotlin WorkManager sample (`examples/…/WorkManagerSample.kt`) and matching E2E test to showcase background uploads with the new API surface, including external signature-provider usage.
- Added `AndroidAssemblyListener` to replace the old `AssemblyProgressListener`
- Updated samples, documentation, and tests to use the new asynchronous API
- Added environment-aware Docker tests plus live assembly integration coverage

## 0.1.0 / 2025-10-15

- Added support for external signature generation to improve security ([#19](https://github.com/transloadit/android-sdk/issues/19))
  - New constructors in `AndroidTransloadit` accepting `SignatureProvider` instead of secret
  - Enables secure signature generation on backend servers instead of embedding secrets in APK
  - Prevents secret extraction through APK decompilation
  - Added comprehensive documentation and examples for signature injection
  - Added unit tests for signature provider functionality
- Adopted `com.transloadit.sdk:transloadit:2.1.0` and tus-java-client 0.5.1 to match java-sdk
- Added Docker-based test harness for reproducible local builds

## 0.0.10 / 2024-03-20

- 0.0.9 has been published without AAR files, this release ships them.

## 0.0.9 / 2024-03-20

- Updated dependency for Transloadit Java SDK to 1.0.0
- This update includes the updated signature authentication method, which is now required for all requests.

## 0.0.8 / 2023-07-17

- Changing method signatures including Activity to Context in order to make the SDKs usage more flexible.
- This is considered as not breaking, as a Activity is a Context, and the SDK will still work as before.

## 0.0.7 / 2022-10-30

- Updated dependency for Transloadit Java SDK to 0.4.4 => includes Socket-IO 4 and a security patch
- Updated to androidx.appcompat:appcompat:1.5.1
- Set compileSdkVersion to 31, and targetSdkVersion 31

## 0.0.6 / 2022-02-03

- Update dependency for Transloadit Java SDK to 0.4.2
- Add Android SDK version to Transloadit-Client header
- Updated Tus-Android to 0.1.10

## 0.0.5 / 2022-01-10

- Update dependency for Transloadit Java SDK to 0.4.1,
  this update is recommended as it contains patches for known security vulnerabilities.

## 0.0.4 / 2021-02-25

- Update dependency for Transloadit Java SDK to 0.1.6

## 0.0.3 / 2018-07-18

- Update dependency

## 0.0.2 / 2018-04-07

- Initial release
