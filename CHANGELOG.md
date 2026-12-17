# AL NAJMA Changelog

## Unreleased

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
