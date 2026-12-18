# AL NAJMA GitHub Release updater

The app checks the latest published release at the public GitHub Releases API endpoint for `Nejuz7/ALNajma`. A release must include an APK and `release.json`. The app uses the APK's asset name to select the matching `browser_download_url` returned by GitHub, checks the published asset size, and verifies the APK SHA-256, package ID, increasing version code, and installed signing certificate before opening Android's standard installer.

For the manual Android Studio publishing process, see [manual-release-guide.md](manual-release-guide.md). Manual release publishing needs no GitHub Actions or Supabase configuration. The existing updater also continues to read older releases that contain `release-metadata.json` and the adjacent `.sha256` asset.

The release tag must be `v<versionName>`, and the release must be published (not a draft or prerelease). The repository and its releases are public so the app can access assets without credentials. Do not replace the existing production signing key.
