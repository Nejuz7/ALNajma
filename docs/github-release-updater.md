# AL NAJMA GitHub Release updater

The Android updater reads `https://api.github.com/repos/Nejuz7/ALNajma/releases/latest` without credentials. The repository and its published Releases must be public for this endpoint and its APK assets to work without authentication. The app uses the release's `release-metadata.json`, APK asset, and adjacent `.sha256` asset; it does not use Actions artifacts or source archives.

## Publishing a release

Configure these GitHub Actions repository secrets with the **existing production signing identity**:

- `ALNAJMA_RELEASE_KEYSTORE_BASE64`: base64 encoding of the existing JKS/PKCS12 keystore.
- `ALNAJMA_RELEASE_STORE_PASSWORD`
- `ALNAJMA_RELEASE_KEY_ALIAS`
- `ALNAJMA_RELEASE_KEY_PASSWORD`

Do not commit the keystore or passwords. Run **Actions → Publish AL NAJMA GitHub Release → Run workflow** with a strictly increasing numeric `version_code`, a `version_name`, and release notes. The workflow rejects a release that does not exceed both the project baseline and latest published metadata, signs with the configured existing key, verifies the application ID/version/certificate, and publishes an APK, SHA-256 file, and metadata JSON as release assets. Release tags use `v<versionName>`.

The app requires these metadata fields:

```json
{
  "applicationId": "com.alnajma.app",
  "versionCode": 4,
  "versionName": "0.4",
  "apkAssetName": "al-najma-0.4.apk",
  "checksumAssetName": "al-najma-0.4.apk.sha256",
  "sha256": "<64 hexadecimal SHA-256 characters>",
  "signingCertificateSha256": "<64 hexadecimal certificate SHA-256 characters>",
  "mandatory": false
}
```

The metadata version name must match the release tag (`v0.4`). The listed release assets must have HTTPS `browser_download_url` values and their API-reported sizes are checked. Before installation the app verifies downloaded size and SHA-256, application ID, version code, and signing certificate against both release metadata and the installed app. Android's system installer asks the user to confirm installation; same package and signer preserve application data.

## Current availability

The updater code can check and install releases, but a release must first be published and the four existing-key secrets must be configured in GitHub Actions. Do not rotate or replace the production signing identity. The local project intentionally contains no credentials.
