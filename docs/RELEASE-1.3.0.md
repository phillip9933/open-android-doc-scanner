# Scanner SDK 1.3.0

## Breaking changes

- Apps that use `scanner-ui-compose` need compile SDK 37.1 and Android Gradle Plugin 9.3.1 or later. You can keep your current target SDK. The minimum Android version remains API 26.
- If your app still builds with compile SDK 36, keep all scanner modules at 1.2.0 until you can update the build tools.

## Changed

- The scanner UI uses Compose BOM 2026.11.01. The sample and test apps use Gradle 9.5.0 and Kotlin 2.4.21 with built-in Kotlin support in the Android Gradle plugin.

## Fixed

- The sample app could get stuck loading the image when you selected a region for OCR. The region selector now uses the same preview as the results screen and reports unreadable images.

## Build information

- Download the Maven ZIP and `SHA256SUMS`. Run `sha256sum --check SHA256SUMS` before you extract the ZIP.
- Follow the [host build instructions](https://github.com/phillip9933/open-android-doc-scanner/blob/v1.3.0/docs/INTEGRATION.md#host-build-requirements). Update all `dev.offlinescan` modules together to `1.3.0` and rebuild your app.
