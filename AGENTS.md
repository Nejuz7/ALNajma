# AL NAJMA project instructions

- Maintain the existing Android application and its user data; avoid replacing architecture or unrelated screens.
- Keep the application ID `com.alnajma.app` and preserve SQLite data. Database version changes require a non-destructive migration; never use destructive migration or delete user data.
- Optional inventory description, model number, purchase price, and selling price must remain optional. Store missing prices as SQL NULL and preserve an entered zero as zero. Require an explicit valid invoice unit price before invoice export.
- Preserve the approved AL NAJMA branding, invoice calculations, English/Arabic layouts, and PDF export behavior. Do not add Kuwait VAT/tax calculations.
- Keep invoice rendering paginated on A4, with dynamic product row heights, repeated table headers, background/watermark on every page, and totals only on the last page.
- The updater reads the latest public GitHub Release without credentials. Its `release.json` declares version, package, APK asset name, SHA-256 and release notes; the updater resolves the asset download URL from that release's GitHub API response, then verifies APK checksum, package ID and the installed signing certificate. Preserve compatibility with the earlier `release-metadata.json` format. Never embed private tokens, signing secrets, or service-role credentials in the app or repository.
- Work on a descriptive feature branch. Never force-push or push directly to `main`; stage only task-related files and review diffs and secrets before committing.
- Build and run relevant verification for requested changes. Report device/API coverage accurately and do not claim unavailable checks passed.
