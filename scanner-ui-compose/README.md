# Compose flow

`dev.offlinescan.ui.ScannerFlow(config, outputDirectory, saveDestination, includeDiagnostics, onResult)` supplies one capture/import/edit/page-review session. Place it in MaterialTheme and keep the values stable for that launch. Handle Completed/Cancelled/Failed by leaving the route. Successful outputs stay host-owned.

The session keeps captures and private copies of picked images in the app cache. It moves each finished file into its directory without re-encoding it. It leaves the provider's original untouched. Disposal discards the temporary files after processing ends. `includeDiagnostics` defaults to `false`. When enabled, export includes untouched source images and rendered-page companions for inspection, and review labels the bounded preview with its source dimensions.

`saveDestination` is an optional composable slot for a host-provided save-location control. It receives `enabled = false` while processing or exporting. When omitted, the flow retains its default read-only “On this device” destination field. Keep `onResult` last so existing trailing-lambda calls continue to work.

```kotlin
ScannerFlow(
    config = ScanConfig(),
    outputDirectory = outputDirectory,
    saveDestination = { enabled ->
        OutlinedButton(onClick = openDestinationPicker, enabled = enabled) {
            Text(destinationLabel)
        }
    },
    includeDiagnostics = true,
    onResult = ::handleScanResult
)
```

Use API26+, Camera permission for capture only, and the system picker for imports. The full review list and controls scroll together; crop has dragging, magnified detail, labeled sliders and small directional corner steps. Strings are overridable/localizable. Printed-photo mode defaults to PHOTO. UI recomposes bounded previews from original pixels and edit parameters.

Displayed bitmaps are Android-GC-owned because Compose/RenderThread can retain draw lists after state changes. Undelivered worker results recycle explicitly; source/native render allocations also have explicit cleanup. Preview/source work is tracked through a session lifetime lease. Export cancellation uses a token and preserves cancellation, and undelivered committed outputs are removed without deleting previous successful scans.

The sample instrumentation uses only synthetic files and deterministic picker results, plus an emulator camera scene. It exercises 200% fonts/dark theme, manual import/crop/appearance, two-page reorder/PDF, invalid image failure, cancellation and manual camera capture. These are not TalkBack, physical-camera, or host-app acceptance claims.
