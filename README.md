# AL Najma Android Prototype v0.3

A native Kotlin Android Studio starter project for AL Najma.

## Requirements
- Android Studio (current stable recommended)
- JDK 17
- Android SDK Platform 35
- Internet connection for the first Gradle sync

## Open
1. Extract this ZIP.
2. Android Studio -> Open -> select the `AlNajma_Android_Prototype` folder.
3. Allow Gradle sync.
4. Connect an Android phone with USB debugging enabled, or create an emulator.
5. Press Run.

Minimum Android version: Android 6.0 (API 23).

## Included in this prototype
- Home dashboard and navigation
- CCTV storage calculator (bitrate-based; FPS is reference only)
- Local SQLite inventory
- Search across brand, category, model and specification keywords
- Brand and category filters
- Product details and editable wholesale/retail prices
- Add custom products
- Billing with inventory product selection, quantity and editable unit price
- PDF invoice export and Android share sheet
- Branded invoice PDF with AL Najma logo, navy header and gold accents
- Local invoice/customer history saved in SQLite
- User-provided AL Najma logo in launcher icon, billing screen and PDF invoice
- Catalogue Manager demonstration import from bundled JSON data

## Important limitations
- Product records are illustrative sample data, not verified manufacturer catalogue records.
- Catalogue Manager currently imports the bundled demo JSON. It does NOT scrape manufacturer websites or download official catalogues yet.
- Product photographs are not bundled in this prototype.
- DOCX export, customer history, stock quantities, cloud backup and real catalogue connectors are future milestones.
- Wholesale/retail prices are local editable fields and are not overwritten by catalogue refreshes.
- Catalogue refresh updates product specifications for matching model numbers while preserving locally edited prices.
- Invoice history stores invoice summary and line-item snapshots locally; the prototype currently shows saved invoice summaries rather than reopening old PDFs.
- The invoice PDF prototype currently supports up to 17 item rows per invoice.
- The calculator estimates storage from the entered bitrate. FPS is not multiplied a second time.

## Project structure
- `app/src/main/java/.../MainActivity.kt` - screens, navigation, calculator, billing and PDF export
- `app/src/main/java/.../ProductDb` - SQLite database helper (same source file)
- `app/src/main/assets/catalogue_demo.json` - demonstration catalogue data

## Notes
This is a starting prototype, not a production-ready accounting application. Test calculations and generated invoices before using them commercially.
