# Camera integration

`ScannerCamera(context, lifecycleOwner, previewView, config, onAnalysis, onAutoCapture, onError)` owns only its own CameraX use cases. Request Android CAMERA permission before `bind()`. The binding waits for a nonzero PreviewView layout. `close()` is idempotent and also runs when the owner is destroyed. CameraX stops camera streams with the owner's lifecycle; STOP additionally cancels obsolete analysis and clears the stability window.

`onAnalysis`, `onAutoCapture`, `onError` and `onSaved` run on the main thread. In `onAutoCapture`, choose a new destination and call `capture(file, automatic = true, onRejected = { message -> showHint(message) }, onSaved = { saved -> addPage(saved) })`. Supply your own handlers for rejection and success. The shorter `capture(file) { ... }` overload takes a manual photo. Use `captureWithDetection` to receive the saved JPEG and the detection from the selected image. The detection can be null.

The automatic request reserves the scene. A manual capture can repeat the same page. The camera rejects concurrent requests and existing destinations. The final move preserves files created by other writers. On close, the camera removes its temporary files and any saved capture that it has yet to deliver. No result callback runs after close. `onError` reports capture errors.

If a lifecycle stop, a new camera binding or a canceled still check interrupts a capture, the camera calls `onRejected` once on the main thread. Use this callback to enable the shutter again. Closing the camera cancels pending callbacks.

## Preview and captured image coordinates

Use `FIT_CENTER` or `FILL_CENTER` with `PreviewView`. The ready-made scanner uses `FILL_CENTER`. Preview, JPEG capture and analysis share one `UseCaseGroup` with `previewView.viewPort`. Analysis converts CameraX YUV to a bitmap. It applies `ImageProxy.cropRect` and `imageInfo.rotationDegrees` in one operation and closes the `ImageProxy` before OpenCV work. Detection corners describe **the cropped, upright analysis image**, normalized to [0,1] in TL, TR, BR, BL order.

Use `camera.normalizedToPreview(point)` for overlay pixels relative to `PreviewView`. `analysisImageSize` gives the upright dimensions. `ViewportMapping.toPreview` uses the smaller scale for `FIT_CENTER` and the larger scale for `FILL_CENTER`. Match the size and origin of the overlay to `PreviewView`. If the parent has different padding, include the offset of `PreviewView`. A size or rotation change causes the camera to discard old results and bind again. Only the rear camera is supported.

JPEG capture selects the highest available resolution and retains CameraX's crop/EXIF metadata. Import through OpenCvProcessor, which handles EXIF upright orientation. The common viewport aligns normalized analysis/capture content, subject to CameraX sensor-to-output rounding at stream resolutions; full-resolution detection on the saved original remains the final source of editable corners. Do not rotate JPEG pixels again in the UI. Resolution, focus, and flash support depend on the device.

## Analysis and auto capture

KEEP_ONLY_LATEST backpressure plus one worker prevents stale processing queues. Frames are accepted no faster than every 180 ms, and at most one main-thread analysis delivery is pending. The analysis stream requests approximately 960x720 with device-supported fallback; OpenCV also bounds its detection image internally. ImageProxy closes in every path, and all owned Bitmap allocations recycle after use.

When a photo is ready for processing, the worker can skip a preview frame to check or save the photo first. If you supply a custom bitmap detector, call `Cancellation.check()` between expensive steps. Release temporary resources on cancellation. The camera owns the preview bitmap.

The camera copies the scene signature before it sends a preview result to the main thread. It also copies the signature from a custom still detector. The detector can reuse its list on the next call. Treat the signature in each callback as read-only.

The default gate requires confidence of at least 0.72, brightness from 0.18 to 0.98 and an average corner displacement of at most 0.018 from the initial outline. The usual wait is 900 ms. Sharpness must be at least 60 unless the detector reports a page with little detail and the scene has no known print. A gap over 600 ms or a lifecycle pause clears the stability measurements.

[Automatic capture](../docs/ARCHITECTURE.md#automatic-capture) can start after four or more consecutive sharp frames over at least 500 ms. Use `AutoCaptureGate(AutoCaptureGate.Settings())` for a fixed 900 ms minimum. After a successful capture, the gate requires a mean absolute difference of at least 0.12 across the 64 grayscale cells for 400 ms before another automatic request. A page that looks very similar to the previous page may require the manual shutter.

## Verification

JVM tests cover duration, confidence/exposure/sharpness rejection, gradual cumulative motion, dropped/reversed timestamps, duplicate lockout, transient scene changes, capture concurrency, manual duplicate capture, lifecycle reset, failed-capture retries, throttle rate, and FIT_CENTER mapping/round trips. They do not emulate camera hardware.

Before release, test on physical rear cameras: portrait/landscape and 180-degree display changes; a printed rectangular grid in all four corners; overlay/captured JPEG alignment including EXIF; normal/low light, glare, shadow, motion and focus; torch absence/presence; permission denial; navigation/background/resume while analyzing and while capturing; repeated shutter taps; two similar pages versus a visibly different scene; rotation/resizing during analysis; memory across long sessions; destination storage failure. Confirm every preview/capture stream stops after close and the rest of the app's camera use cases remain intact. The camera module needs no network permission or network calls.
