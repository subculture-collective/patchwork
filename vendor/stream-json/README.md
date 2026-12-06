# stream-json 3.9.0 compatibility package

`LICENSE` and `src/jsonl/parser.js` are copied unchanged from the upstream npm 3.9.0 tarball. Its SHA-512 integrity is `sha512-kL2w6owYCdzCRApK9/9HI7Vgrd+0iWE5tTGc8P/AS2AdPoHcFTQwUek66sbMpfaX73lgHvDN+u1AoRC/dzB1Hw==`. No other upstream file is included.

MinIO 8.0.7 (the latest release, and its `master` at 8.0.8) depends on stream-json `^1.8.0`, which Dependabot reports for GHSA-528h-pc64-c93x, GHSA-mjw6-4jj6-33hc and GHSA-hqr4-qq8f-hg3x; no 1.x release is patched. MinIO uses only the JSONL parser, in `NotificationPoller` (`listenBucketNotification`), through `require('stream-json/jsonl/Parser.js').make()`. stream-json 3.x renamed that file and dropped `make()`. The added `compat/jsonl-parser.cjs` restores that entry point on top of the 3.9.0 parser, which emits the same `{key, value}` items. The advisories concern stream-json's filters, `Assembler` and JSONC parser, none of which this package ships.

The root override selects this package; remove it when MinIO depends on a patched stream-json directly. Rollback restores the previous override and lockfile, which reintroduces the reported stream-json 1.9.1.
