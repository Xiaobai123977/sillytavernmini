# STmini Android Architecture Charter

This repository is the independent native Android rewrite of STmini. Legacy implementation and reference materials remain external read-only sources.

## Technology and product boundary

The application uses Kotlin, a pure JVM core, and a single-Activity Jetpack Compose shell. The core reproduces SillyTavern asset and behavior semantics while preserving PNG, CharX, BYAF, and JSON compatibility. The extension ecosystem targets Tavern Helper and LittleWhiteBox. Memory behavior follows BASS concepts, and modern LLM integration follows Pi patterns.

## Layering

```text
Compose UI (:app) -> Feature ViewModel -> Application / Core Engine (:core-engine)
  -> Domain Ports (:core-model) -> Adapters (:core-storage, :core-llm, :core-runtime)
```

`:core-model` owns immutable domain contracts and ports. Facade implementations belong to `:core-engine`. Storage and LLM modules are orthogonal adapters and depend on `:core-model`, with no dependency between them.

## Pure JVM and Android boundary

`:core-runtime` owns platform-agnostic extension runtime protocols, permissions, `ScopeEpoch`, `Revision`, bridge envelopes, and neutral models. Android `WebView`, `WebViewAssetLoader`, and JavaScript injection belong to the `:app` WebView adapter or a future `:android-webview` module. Web content requires multi-origin separation and strict Content Security Policy isolation.

Core interfaces expose no filesystem paths. `ByteSource` and `ByteSink` support byte streams and future Android SAF `content://` sources without `java.io.File` or `java.nio.file.Path` in the model API.

## Crash-recoverable storage

Blob writes use a durable operation record with `operationId`, `sha256`, `version`, `state`, and `createdAtEpochMs`. `BlobCommitState` distinguishes `PENDING`, `COMMITTED`, and `ORPHANED`. Recovery reconciles pending records and durable blob contents, promoting verified commits and identifying unreferenced blobs as orphaned.

## Lossless compatibility

1. Container-level fidelity preserves container structure, unknown chunks or entries, paths, and payload bytes when editing and exporting the same container format.
2. Semantic-level fidelity preserves all understood and unknown document fields through `RawJsonDocument` and canonical JSON operations.
3. Re-encoding may change representation only when exporting to another format. It must preserve semantic fields and must not claim to recreate container-specific structure that was not retained.

## Streaming and presentation

Streaming text snapshots are separate from lifecycle events. Text and thinking snapshots are accumulated independently from completion, failure, and cancellation signals. UI snapshot publication is throttled to 16–50 ms intervals to avoid O(n²) Compose recomposition as generated text grows.

## Build and quality

JVM modules target Java 17 bytecode and use JUnit 5. Keep contracts immutable, preserve optimistic concurrency at write boundaries, and test negative cases alongside normal behavior.
