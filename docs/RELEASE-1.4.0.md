# Scanner SDK 1.4.0

## Added

- Use `ScanSession.createPage` to write a new original directly into a session. Use `import` to copy a file that belongs to the host.

## Changed

- Automatic capture can use sharp, steady frames sooner after a small hand movement or a page change. The scanner still checks for duplicate pages.
- The scanner gives captured photos priority over preview analysis. It still compares two full-resolution photos and keeps the sharper acceptable original without recompression.
- The scanner can move a private camera file into the session without a second copy.

## Fixed

- A late preview result could interrupt an automatic capture. The scanner now waits for a fresh result if the corners still match.
- A custom detector could change the stored brightness samples for a previous page.
- Cancellation before import could leave a temporary camera file in the cache.

## Build information

- Update all `dev.offlinescan` modules together to `1.4.0` and rebuild the app. Run `sha256sum --check SHA256SUMS` before you extract the Maven ZIP.
- This version uses the same build tools as 1.3.0. The sample uses compile SDK 37.1, Android Gradle Plugin 9.3.1 and Compose BOM 2026.11.01.
- Test automatic capture on the target phone. Camera hardware and lighting affect focus time and image quality.
