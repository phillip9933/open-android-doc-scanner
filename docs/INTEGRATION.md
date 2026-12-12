# Generic host integration (OpenCloud / Kura)

No host repositories or accounts were modified. Examples express the boundary only; host APIs and acceptance must be checked in their actual repositories.

## Host build requirements

The Compose UI in Scanner SDK 1.3.0 uses Compose BOM 2026.11.01. Apps that use this UI need compile SDK 37.1 or later. Android lists [Android Gradle Plugin 9.3.1 as the minimum for SDK 37.1](https://developer.android.com/build/releases/about-agp#api-level-support). The sample and test apps use that plugin with Gradle 9.5.0 and Kotlin 2.4.21.

If you must use compile SDK 36, keep all scanner modules at [1.2.0](https://github.com/phillip9933/open-android-doc-scanner/releases/tag/v1.2.0).

Install Android SDK Platform 37.1 and Build Tools 36.0.0. Set the compile SDK in the app module.

```kotlin
android {
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
}
```

You can keep the current target SDK. The minimum Android version for the scanner is still API 26. Android Gradle Plugin 9 uses built-in Kotlin. See the [Kotlin migration guide](https://developer.android.com/build/migrate-to-built-in-kotlin) before you update an existing app.

## Source integration

Include the scanner modules in the host build (or consume the generated local Maven repository described in RELEASE.md). Depend on `scanner-ui-compose` for the complete flow. For custom UI depend on core, processing and export only; none requires host accounts, wallet models or networking.

The UI library merges CAMERA permission and camera hardware is optional. Import uses Android's document provider; no broad media/storage permission is requested. A processing-only consumer has no CAMERA permission. OpenCloud/Kura should choose their supported min SDK, application theme, native ABIs and FileProvider. API 26/64-bit support is the SDK default; incompatible host requirements need an explicit compatibility decision.

Keep the host's `ScanConfig` values stable while collecting pages. Changing a value starts a fresh scanner session and discards the previous session's unsaved pages. The mode picker inside the scanner changes how the next page is captured and keeps pages already collected.

For AI-assisted page detection with a custom configuration, pass `ScanConfig(detectionMode = DetectionMode.AI)`. The ready-made flow uses AI when called without a configuration. An explicitly constructed `ScanConfig()` defaults to Standard. Custom capture UIs can use one `DocumentOutlineFallback` per analysis stream, pass monotonic milliseconds to `onFrame`, and use `refineStill` for a captured or imported document. The viewfinder checks edges on the first AI miss and skips one repeated check after an unsuccessful probe in the same scene. On still documents the ready-made flow uses the measured edges when the outlines have at least 90% intersection-over-union. For a partly covered corner, the flow can accept a larger outline with at least 80% overlap if three corners agree, the fourth stays close, and the edge detector has higher confidence of at least 0.80. The ready-made flow has one more check for a text block on pale paper. It can select a stronger outline that is at least twice as large. This requires a clear margin, four faint paper edges and no continuous boundary around the text block. This check needs the original pixels. It applies only to document stills and imports.

The existing `onStill` method runs the edge detector only after an AI miss. The low-level learned and OpenCV detectors remain independently callable.

## Camera permissions

The scanner adds no `INTERNET` or `ACCESS_NETWORK_STATE` permission. No manifest override is necessary. Your app keeps the permissions it declares for other features.

The scanner uses CameraX 1.7.0 for still images. It excludes the video recording dependency that brings in Media3. If your app records video, declare its video dependencies directly and check the merged app manifest.

Gradle module metadata pins ONNX Runtime Android to 1.28.0. This Android build has no telemetry initializer. If another library requires a newer runtime, Gradle can report a version conflict. Check the resolved dependencies before you override the version. A different runtime can add network permissions and start telemetry when the app opens.

## Optimized Android builds

Scanner SDK 1.2.0 and later package R8 consumer rules with the processing and optional OCR libraries. These preserve the Java names used by OpenCV, ONNX Runtime, Tesseract and Leptonica. The ONNX Runtime rule covers the entire `ai.onnxruntime` package, including classes used by other features in the host app.

Test a minified build of your app on each supported ABI. Open the scanner, detect a page with both detectors and, if you ship OCR, recognize text with your bundled models. The SDK verification host checks native startup without bundling language data.

## OpenCloud-shaped adapter

```kotlin
// In a scanner-only host route. Upload is host work after completion.
ScannerFlow(config = ScanConfig(mode = ScanMode.DOCUMENT),
    outputDirectory = File(context.filesDir, "pending-scans")) { result ->
    when (result) {
        is ScanResult.Completed -> {
            // Present host naming/destination UI; then enqueue host upload.
            onLocalScanReady(result.output.files, result.output.mimeType)
        }
        ScanResult.Cancelled -> dismissScanner()
        is ScanResult.Failed -> presentHostError(result.error)
    }
}
```

Never delete the returned files until the host has persisted/uploaded them successfully or the user explicitly discards them. Upload cancellation and scan cancellation are independent.

## Kura-shaped adapter

```kotlin
ScannerFlow(config = ScanConfig(mode = ScanMode.CARD, cardFrontBack = true),
    outputDirectory = File(context.filesDir, "pending-card-images")) { result ->
    when (result) {
        is ScanResult.Completed -> onCardImagesReady(result.output)
        ScanResult.Cancelled -> dismissCapture()
        is ScanResult.Failed -> presentHostError(result.error)
    }
}
```

Host explicitly chooses front/back order, categories and attachment rules. Card capture returns images. The host can pass them to the [optional OCR module](OCR.md) to read text. The host verifies names and numbers before it adds a card. Card images can contain sensitive data; host storage/backup policy remains host responsibility.

## Acceptance recipe

1. Resolve the local Maven artifacts and run each host's actual build, lint and tests; inspect resolved versions/merged manifest for incompatibility or added permissions.
2. Launch while signed out and while offline without enabled Google Play services. Import from a document provider; deny camera permission and confirm usable import/manual recovery.
3. Complete/cancel/fail a session and verify the host route handles all outcomes once, naming/sharing/storage work through host mechanisms and outputs survive navigation.
4. Exercise large font, TalkBack, light/dark, configuration changes/background/process death. Active sessions intentionally discard; host does not interpret cancellation as failure.
5. Capture front/back cards and multi-page documents, reorder/replace/remove, confirm host retains the final page order and dimensions.

These examples have not been integrated or accepted in OpenCloud or Kura. No host-specific API names are represented as verified calls.

## Output detail and sample diagnostics

Update all scanner modules together and recompile the host. See the [1.3.0 upgrade notes](https://github.com/phillip9933/open-android-doc-scanner/blob/v1.3.0/docs/RELEASE-1.3.0.md). Default rendering allows 8192 pixels per edge and 24MP, bounded by the 384MB working estimate; inspect actual output dimensions and warnings. PDF preserves the per-page render budget regardless of document length.

`includeDiagnostics` defaults to false on ScannerFlow/AndroidExporter. Enabling it retains original copies and rendered JPEG pages in the committed output, exposed as `ScanOutput.diagnostics`; hosts must delete these with the rest of their owned output. The sample enables it for testing and provides sharing, dimensions and 100% viewing. Its Pictures/Download export and last-result reopening are sample features, not automatic SDK host behavior.

New optional Kotlin parameters/data-class fields require recompilation; use named `onResult` if an older positional ScannerFlow callback no longer compiles. See [0.7.0 release notes](RELEASE-0.7.0.md).

## Optional OCR

For English/Japanese document text and card regions, see [OCR integration](OCR.md). OCR is a separate opt-in module; existing `ScannerFlow` results are unchanged.
