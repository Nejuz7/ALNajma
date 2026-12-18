# AL NAJMA manual GitHub release guide

This process builds and signs the APK in Android Studio and publishes it manually. The in-app updater reads the latest published release through GitHub's Releases API; no GitHub Actions workflow or Supabase service is required.

## 1. Increment the app version

In `app/build.gradle`, increment both Gradle fallback values:

```groovy
def releaseVersionCode = providers.gradleProperty('alnajmaVersionCode').getOrElse('6').toInteger()
def releaseVersionName = providers.gradleProperty('alnajmaVersionName').getOrElse('1.0.2')
```

Use a `versionCode` greater than every version already published. Android compares this integer numerically. Update `versionName` to the version you want customers to see. Keep `applicationId` as `com.alnajma.app`. Do not reduce `minSdk` or change the production signing identity for an update.

Sync Gradle and build the signed release only after confirming the existing production keystore and alias are available locally.

## 2. Generate a signed release APK in Android Studio

1. Open the AL NAJMA project and let Gradle sync complete.
2. Select **Build → Generate Signed Bundle / APK…**.
3. Select **APK**, then the `app` module.
4. Select the existing AL NAJMA production keystore and its existing key alias. Enter its passwords locally in Android Studio; never commit or share them.
5. Select the **release** build variant and finish the wizard.
6. Use the generated APK under `app/build/outputs/apk/release/` (or the exact path reported by Android Studio). Verify it is the release APK, not a debug APK.
7. Copy the APK to a release-named file in a temporary publishing folder, for example `ALNajma-1.0.2.apk`. The metadata filename must exactly match the file attached to GitHub.

Keep the package ID and production signer the same as the installed app. That allows Android to update the existing installation and retain its local business data.

## 3. Calculate and verify SHA-256 in PowerShell

Set `$apk` to the exact renamed APK that will be uploaded, then calculate its digest:

```powershell
$apk = (Resolve-Path '.\ALNajma-1.0.2.apk').Path
$sha256 = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
$sha256
```

Copy this 64-character digest into `release.json`. Calculate it after copying/renaming the APK and before uploading. If the APK changes, calculate the digest again.

To inspect the signer fingerprint for the release metadata, use the Android SDK Build Tools installed with Android Studio:

```powershell
$buildTools = Get-ChildItem "$env:LOCALAPPDATA\Android\Sdk\build-tools" -Directory |
    Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
$apksigner = Join-Path $buildTools.FullName 'apksigner.bat'
$certificateLine = & $apksigner verify --print-certs $apk |
    Select-String 'certificate SHA-256 digest:' | Select-Object -First 1
$certificateSha256 = ($certificateLine.Line -split ':', 2)[1].Replace(':', '').Trim().ToLowerInvariant()
$certificateSha256
```

Compare the fingerprint to the existing production certificate record before publishing. The updater also compares the downloaded APK's signer directly with the installed app, so a mismatched signing key is rejected.

## 4. Create `release.json`

Create a UTF-8 JSON file with these fields. Replace every example value with values from the APK and release being published:

```json
{
  "versionCode": 6,
  "versionName": "1.0.2",
  "packageName": "com.alnajma.app",
  "apkFileName": "ALNajma-1.0.2.apk",
  "sha256": "<paste the actual APK SHA-256>",
  "signingCertificateSha256": "<paste the actual signer SHA-256 without colons>",
  "releaseNotes": "Describe the changes in this release."
}
```

`versionCode`, `versionName`, `packageName`, `apkFileName`, `sha256`, and `releaseNotes` are required. Include `signingCertificateSha256` so the app can reject a release whose declared signing identity differs before download; the downloaded APK is independently checked against the installed certificate as well. Use the full GitHub release notes in `releaseNotes`, and use the same text in the GitHub release description. The release tag must be `v` followed by the exact `versionName`.

The filenames in `apkFileName` and the GitHub asset must match exactly, including capitalization. The digest must be for those exact APK bytes. Do not put passwords, keystores or tokens in this file.

You can generate the JSON from the values above in PowerShell, which avoids a UTF-8 byte-order mark:

```powershell
$releaseInfo = [ordered]@{
    versionCode = 6
    versionName = '1.0.2'
    packageName = 'com.alnajma.app'
    apkFileName = (Split-Path $apk -Leaf)
    sha256 = $sha256
    signingCertificateSha256 = $certificateSha256
    releaseNotes = 'Describe the changes in this release.'
}
$json = $releaseInfo | ConvertTo-Json -Depth 4
[System.IO.File]::WriteAllText(
    (Join-Path $PWD 'release.json'),
    $json,
    [System.Text.UTF8Encoding]::new($false)
)
```

Set the version fields and release notes to the actual release values before running the script, then open `release.json` and confirm them.

## 5. Publish a GitHub Release

1. Open the `Nejuz7/ALNajma` repository on GitHub and choose **Releases → Draft a new release**.
2. Create a new tag in the form `v<versionName>` (for example, `v1.0.2`).
3. Use a release title such as `AL NAJMA 1.0.2` and add the release notes.
4. Attach exactly these required release assets:
   - The signed release APK, with the exact filename recorded in `apkFileName`.
   - `release.json`.
5. Confirm the release is not marked as a prerelease, then publish it. Do not attach an Actions artifact or source ZIP in place of the APK.

The updater finds the APK by matching `apkFileName` against the assets returned for that same release. It obtains the actual APK download URL from GitHub's `browser_download_url`; no APK URL is hardcoded in the app. It obtains the JSON URL the same way. Publishing the release makes those assets available through the public Releases API.

## 6. Test the in-app update

1. Start with an installed AL NAJMA version whose numeric `versionCode` is lower than the release. A release cannot be used to update an installation already on the same or a higher version.
2. Confirm the installed app is signed with the existing production certificate. Debug builds signed with the debug key cannot accept a production-signed update.
3. Open **Settings → Application Updates** and press **Check for Updates**.
4. Confirm the app shows the release version and release notes.
5. Choose **Download Update**. Let the download finish and verify that the app reports a successful integrity check.
6. Choose **Install Update** and approve Android's standard package installer prompt.
7. Reopen AL NAJMA and confirm the new version is installed and existing inventory, invoices and settings remain present.

If the release is not detected, verify it is published (not draft/prerelease), the tag matches `versionName`, the `release.json` and APK are attached to the same latest release, asset names match exactly, and `versionCode` is greater than the installed code. A bad digest, package ID or signer causes the updater to reject the APK before installation.
