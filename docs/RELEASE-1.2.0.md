# Scanner SDK 1.2.0

## Changed

- The scanner follows the edges of angled pages and can recover a partly covered corner. It also corrects page proportions when the camera angle gives enough information.
- Document review renders the preview in memory and skips a temporary PNG file. The scanner checks sharpness and brightness once for the selected crop.
- Automatic capture can shorten the focus wait when recent preview frames are sharp and steady. It still takes two photos and keeps the sharper one.

## Fixed

- Faint paper, uneven shadows and narrow receipts could cause missed pages or a crop around just the text. The scanner now checks the paper edges before it accepts the crop.
- Card scans could stop at a printed panel inside the card.
- Cancelling a capture or leaving the scanner while it was busy could block the next capture or interrupt a file transfer.
- The processing and OCR libraries now include R8 rules for their native code.

## Build information

- Update all `dev.offlinescan` modules together to `1.2.0` and rebuild your app. Verify the Maven ZIP with `sha256sum --check SHA256SUMS` before extracting it.
- The SDK uses CameraX 1.7.0 and Compose BOM 2026.06.01. It excludes the CameraX video dependency. Apps that record video should declare their own video dependencies.
- Gradle module metadata pins ONNX Runtime Android to 1.28.0 to avoid automatic telemetry. If another dependency requires a different version, check your dependency graph. The scanner adds no internet or network-state permissions.
