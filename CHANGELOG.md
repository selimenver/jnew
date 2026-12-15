# Changelog

## 1.1.1 — 2026-12-15

- Fix Windows installer compatibility with Windows PowerShell 5.1 and PowerShell 7.
- Correct native file metadata interop and synchronous handle-based cleanup.
- Require the cleanup race regression to identify `ERROR_SHARING_VIOLATION` specifically.

## 1.0.1 — 2026-12-12

- Hardened project generation with staging, create-new file writes, and no-replace publication.
- Hardened build and clean against symbolic links, provider-reported reparse points, special files, and detectable filesystem boundaries.
- Added bounded source, class, configuration, and tree processing; disabled annotation processing during builds.
- Replaced regex configuration matching with strict standard-library JSON validation.
- Improved smoke-test temporary-directory ownership checks and added security regression coverage.
- Documented security behavior and platform limitations.

## 1.0.0

- First stable release of the jnew Java project generator and CLI.
