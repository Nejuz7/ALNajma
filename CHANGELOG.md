# AL NAJMA Changelog

## Unreleased

- Support manually published GitHub releases using `release.json`, dynamic APK asset URLs, embedded SHA-256 verification, and the installed signer; retain compatibility with the earlier release metadata format.
- Add `docs/manual-release-guide.md` for Android Studio signing, release metadata creation, manual GitHub upload, and device update testing.
- Add portable, integrity-checked business backup and restore for the SQLite database, allowlisted app settings, and linked invoice PDFs; stage restores and roll back interrupted replacements.
- Add the Backup & Restore card to Settings with SAF save/restore, last-backup metadata, sharing, and English/Arabic labels.
- Prepare version 1.0.1 with versionCode 5 while keeping application ID and database schema unchanged.
- Prepare the first official 1.0.0 version with versionCode 4, preserving package ID and SQLite schema version.
- Replace the bottom text-only navigation with evenly spaced cyan-highlighted vector icons and compact labels for all five existing destinations.
- Replace the Supabase updater with public GitHub Releases checks, numeric version comparisons, SHA-256 and signer verification, DownloadManager progress, and the standard Android installer.
- Add a GitHub Actions release workflow that signs with the existing production key and publishes the APK, checksum, and release metadata to GitHub Releases.
- Document GitHub Release publishing configuration; release updates remain unavailable until the first public signed release is published.
- Apply the Home header and bottom-navigation status/navigation/cutout insets once using edge-to-edge WindowInsets, keeping Settings accessible below the system status bar.
- Replace the four invoice footer placeholders with custom networking switch, video intercom, CCTV camera and SMATV dish illustrations; add matching SVG source assets while rendering scalable Canvas vectors in English and Arabic PDFs.
- Visually inspect the Settings target and one-item English and Arabic PDF footers on the API 37 emulator; install the debug update on Nothing A069P (its display was locked during visual review).
- Use the approved italic AL NAJMA invoice wordmark and arrange company contacts, customer details and invoice metadata in the approved three-section header.
- Add compact bilingual invoice footers with four service icons and RTL-aware Arabic ordering; replace the English satellite label with SMATV.
- Restore the cyan-to-blue totals panel with a navy final-total row and keep tax/VAT out of invoice totals.
- Add a home-toolbar Settings screen with installed version, update status, last-check tracking and release notes.
- Verify the corrected one-item English and Arabic invoice PDFs on the API 37 emulator, and install/update the debug APK on the API 37 emulator and Nothing A069P.
- Preserve missing inventory purchase/selling prices as SQL NULL and allow optional model and description without changing database version 6.
- Require a valid per-invoice unit price for invoice items and prevent blank prices from being treated as zero.
- Paginate exported invoices on A4, repeat the table header and background on each page, keep totals on the final page, and preview all pages.
- Align invoice metadata and customer/contact information in three compact columns, and use the approved English/Arabic subtitle and footer copy.
- Raise compile and target SDK to 36 after checking the existing API 23 compatibility paths and AndroidX edge-to-edge handling.

# AL Najma v0.3

- Replaced the earlier invoice PDF layout with the user's supplied blue technology invoice design.
- Added AL NAJMA wordmark, Al Jahra and NETWORKING & SECURITY SYSTEMS.
- Customer details appear on the left; invoice number, date and payment type appear on the right.
- Added six-column product table (#, Product, Qty, Price (KWD), Total (KWD), Action).
- Added faint logo watermark, subtotal, discount, tax, grand total and notes.
- Added fixed business contacts: Nejeeb +965 66995128 and Mahshook +965 66679720.
- Added customer phone/address, payment type, discount and tax fields to the billing form.
- Preserved Android 6.0 minimum SDK and the existing local SQLite inventory and invoice history.

Historical limitation at v0.3: the invoice layout supported up to 17 item rows. The pagination work above supersedes that limitation.
Real manufacturer catalogue connectors and DOCX export were not implemented at that version.
