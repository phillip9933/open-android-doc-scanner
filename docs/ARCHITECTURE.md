# Architecture and decisions

Each scanning flow creates one private in-memory session. The sample can reopen its last completed export, but has no full historical library. Scanning requires no account, upload, model download or internet access. See [camera permissions](INTEGRATION.md#camera-permissions) for the offline defaults and shared library requirements. Optional OCR is available through scanner-core contracts and scanner-ocr-tesseract; hosts supply local models.

## Scope

This public Android library combines native/mobile controls and library distribution controls. App developers can use the scanner interface or call the processing API. The sample app shows the scanner on a device. The published GitHub release contains a Maven archive and its checksum, not a store app. See the [design guide](design.md) for the sample and the shared scanner interface.

## Contracts and boundaries

`scanner-core` is Kotlin/JVM with configuration, normalized upright geometry, immutable edit parameters, typed outcomes, processing contracts and owned session files. It has no Android, CameraX, Compose or OpenCV dependency. `ImageProcessor` accepts `File` and returns project value types. Original session images are preserved and every render starts from the original.

`scanner-processing-opencv` implements the contracts using bounded decode, EXIF normalization, classical contour detection, perspective warp and conservative preset transforms. OpenCV types do not escape public interfaces. Detection can fail honestly; manual crop is always available. Printed-photo defaults to PHOTO, never thresholding or document illumination normalization.

`scanner-camera` uses CameraX with latest-frame backpressure and one analysis worker. `scanner-ui-compose` supplies the ready-made session flow. `scanner-export` renders individual JPEG/PNG or image-based PDF with staged commits and cancellation cleanup. `scanner-sample` demonstrates independent host consumption.

## Platform

Android API 26 minimum, compile/target 36, Java 17 bytecode. API 26 avoids legacy storage/platform lifecycle support; OpenCloud and Kura actual minimum/API compatibility still requires host acceptance. No changes made to either host repository. Native targets arm64-v8a for modern devices and x86_64 for emulators. 32-bit devices are excluded intentionally. AGP 8.13.2, Gradle 8.13, Kotlin 2.2.20, CameraX 1.7.0, Compose BOM 2026.06.01 and ONNX Runtime Android 1.28.0 pinned. OpenCV 4.12.0 Java wrappers accompany source-built core/imgproc/JNI only, using NDK 28.2.13676358. Stock AAR native binaries are excluded because the x86 configuration includes IPP. Exact source/toolchain/flags/notices are retained. Both ABIs pass ELF/ZIP 16 KB alignment; the final x86_64 processing/export runtime was executed with PAGE_SIZE=16384. Physical arm64 acceptance remains pending.

## Ownership and interruption

Final sample compile/target SDK is36, consistent with the current Android16 distribution baseline. Primary target-policy reference: https://developer.android.com/google/play/requirements/target-sdk . This adds no Play services dependency; target API and runtime service dependencies are separate. Initial development used35 and was raised during release review. Dependencies are pinned to tested versions rather than automatically upgraded on every build.

`ScanSession` creates a UUID subdirectory under a caller-provided private cache root. The `import` and `replace` methods copy host files. The `createPage` method gives a writer a fresh path for a new original. The writer must own the data exclusively and close the file before it returns. All three methods enforce the 64 MiB limit and inspect the image dimensions before adding the page. Closing removes only that session directory. Host original files and committed exports remain untouched.

The Compose flow moves a finished capture or the private copy of a picked image into the session with `createPage`. This avoids a second copy in the same cache. The provider's file stays in place. If the flow closes before the capture import starts, the import job removes the delivered temporary file. If the operation stops during inspection or detection, the flow discards the new page.

The Compose flow keeps page order and edits on the main thread. It passes a snapshot to export and serializes access to session files on a worker. Leaving the flow stops new work. The detector and session close off the main thread after the last active page job or camera callback exits. Activity or process interruption discards the active session. Hosts must discard stale private session directories only while no session is active. Export creates a `.pending-UUID` subdirectory, checks cancellation between pages and major stages, and renames to an exclusive committed directory only on success. Completed outputs belong to the host and need explicit host retention/sharing/cleanup.

## Coordinates and resources

Corners are normalized relative to the visually upright original image, TL/TR/BR/BL in clockwise order. EXIF correction precedes detection and rendering. Editing rotation is applied after crop and is independent of corner coordinates. For an angled page, the renderer estimates the original width-to-height ratio from the four corners. It assumes a flat rectangular page, square pixels and a centered camera. It uses measured side lengths when perspective is ambiguous or the correction would require excessive enlargement. Convexity, nonintersection, finite bounds, minimum area and output limits are enforced before warp. Live detection uses low resolution; export uses bounded higher resolution. Camera shared viewport crops analysis and still capture consistently, then rotates analysis upright. Detection suggestions must still be reviewed on the captured image because shutter timing can move the document.

Review and appearance previews use the same rendering path as export, with a separate pixel budget. The UI caches the returned bitmap in memory without writing a temporary PNG.

Native Mat objects, bitmaps, camera frames, PDF documents and streams have explicit lifetimes. Cancellation is checked cooperatively; single codec/native calls cannot be interrupted midway. Memory and latency gates must be evaluated on target devices. Image-based PDF streams each processed JPEG into a PDF image object without decoding it again. Only one page is processed at a time; raster resolution is independent of page count. PDF physical page dimensions use 300 pixels per inch, while ExportedPage reports actual raster dimensions. Physical-device peak-memory acceptance remains required.

## Release boundaries

Deferred: searchable PDF, simultaneous multi-document detection, book dewarping, multi-frame glare removal, generative reconstruction, cloud, cross-platform UI and model training. Card mode produces images that the optional OCR module can recognize. It performs no identity verification or wallet-field extraction. See [OCR ownership and integration](OCR.md).


## RC8 shared detection and capture

This section records RC8 behavior. In the current source, `ScanConfig` still defaults to Standard, while `ScannerFlow` and the sample default to AI. See the RC9 entry in [quality history](QUALITY-REPORT.md); this default change does not establish better detection on every input.

Experimental learned single-document detection uses bundled DocQuadNet-256 and ONNX Runtime CPU inference. Both detectors return the same Detection/Quad values and document-interior quality metrics; the UI injects the selected detector for live, still and imported images. Settings switches close the old camera generation, pause capture and reset outline tracking while preserving session pages. In the ready-made flow, Standard checks the current frame on the first AI miss. An unsuccessful check skips one repeat in a similar scene. The document path decodes the still once. It looks for four straight edges near the learned outline. If the local search fails, it runs the full contour detector. The detector can extend two measured sides across a short corner obstruction. All four sides still need pixel evidence. For a narrow receipt, the detector searches a wider strip at each short end. For pages in shadow, it estimates the local illumination before it looks for weak edges. It checks each edge against the original pixels. The processor measures brightness and sharpness once, after it selects the outline. See [outline selection](INTEGRATION.md#source-integration) for the acceptance criteria. Review reuses the detection from the saved capture. Model errors propagate to the existing error handling. Standalone settings apply within the current session; hosts may supply DetectionMode in ScanConfig. Processing-only users explicitly call LearnedDocumentDetector on a worker and close it after jobs finish; OpenCvProcessor remains the Standard implementation.

RC9 update: following user physical-phone feedback that AI detects documents substantially better, the standalone app and the ready-made ScannerFlow default now select AI; explicitly constructed ScanConfig retains its Standard default for existing custom hosts. Standard remains selectable in settings. The bundled weights, decoder and capture-quality thresholds are unchanged; synthetic limitations remain recorded in RC8 evidence.

## Automatic capture

The preview can show an outline before the page is ready for capture. [AutoCaptureGate](../scanner-camera/src/main/kotlin/dev/offlinescan/camera/AutoCaptureGate.kt) uses the raw corners of the page. The default gate can request capture after four or more consecutive frames over at least 500 ms. The maximum interval between these frames is 250 ms. Each frame must have a confidence score of at least 0.80, a brightness of 0.22 to 0.95 and a sharpness score of at least 120. At least four of the nine areas inside the page must show detail.

Brightness must stay within 0.04 of the first frame. Sharpness must stay at or above 70% of the highest score in the sequence. The gate checks each corner against its initial position. It uses the last two distances from the initial outline to check for drift. A larger oscillation can qualify if the outline returns near a position seen earlier in the sequence.

If the phone moves slightly and then stops, the gate can also check the new position. This check starts a separate sequence of at least four sharp frames over at least 500 ms. Each corner must stay within 0.004 of its position in the first frame of that sequence. The reference stays fixed. The same checks for image quality, time between frames and page changes apply.

The gate also tracks the usual 900 ms wait. If the first frame has a low score, a later sequence of sharp frames can still qualify early. After a successful capture, a new page can show stability during the 400 ms check for a scene change. The gate must confirm the change before it can request capture. To use this early evidence, the page must stay distinct from the previous page. A pending capture request or a shot in progress prevents the gate from collecting evidence for the next page. To set a fixed minimum time, supply explicit `AutoCaptureGate.Settings` to the gate.

[ScannerCamera](../scanner-camera/src/main/kotlin/dev/offlinescan/camera/ScannerCamera.kt) crops and rotates the preview in one operation. It measures frame age from the start of analysis. Two recent frames of the same page can end the wait for autofocus if they show stable corners, exposure and sharp detail. Both frames must enter analysis after the focus request.

If the phone moves slightly during focus, the scanner can use three consecutive sharp frames with intervals of 160 to 250 ms. The initial image must also show sharp detail. Each corner must stay within 0.016 of its position at the focus request. The first and last outlines must agree within 0.004 at every corner. The middle frame can move farther only if the first and last outlines are near the original position. Otherwise all three outlines must agree within 0.004. These distances use normalized image coordinates.

After the camera reports successful focus, the scanner continues to check frames during the usual 250 ms wait. It can check the shutter 80 ms after the last qualifying frame. It keeps the earlier of the two times. A focus failure or timeout before the frames qualify keeps the full wait.

The camera checks the page corners again before the first automatic shot. If the latest result is more than 600 ms old but the corners still match, the camera waits up to 600 ms for one fresh frame. Missing or displaced corners cancel the attempt. The camera compares two original JPEGs and saves the sharper acceptable image without recompression. Manual capture keeps its original focus timing. Capture cancellation and lifecycle interruption remove owned staging files. Manual capture remains available when automatic quality requirements cannot be met.

The main thread completes an interrupted capture once, even if the worker detects the interruption first. The [camera callback](../scanner-camera/README.md) lets the host enable the shutter again. If a file move finishes after cancellation, the worker removes the undelivered image.

The preview detector and the JPEG checks use one worker. When a JPEG is ready to check or save, [StillTasks](../scanner-camera/src/main/kotlin/dev/offlinescan/camera/StillTasks.kt) gives that work priority. The analyzer closes a queued preview frame before conversion or stops at the next cancellation check. Analysis can continue while the camera takes each photo.

For each photo, the AI detector reads the image dimensions and EXIF orientation together before it decodes the pixels. [CaptureQualityPolicy](../scanner-camera/src/main/kotlin/dev/offlinescan/camera/CaptureQualityPolicy.kt) checks the outline and scene before the camera requests any additional quality measurement. Both automatic photos must pass the same checks to qualify. If a manual photo has no reliable outline, the camera uses the preview corners to check for blur only when the scenes match. The camera keeps the manual photo in either case.
