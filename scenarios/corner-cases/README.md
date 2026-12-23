# Corner-case scenario portfolios (INT-401)

One small portfolio file per corner case (`CC-01`..`CC-24`) and per gap (`G-C1`..`G-C8`, `G-F1`..`G-F10`) of `docs/corner-cases.json`. `CC-12` has no file (written reason in the JSON).

- Test data only. Nothing in the image reads this directory.
- Fully deterministic: fixed prices only, quote feed `MANUAL` (or none), no `latest` price from a feed. Currency pairs (EUR/USD) are exchange-rate securities inside the file, so no ECB download is involved.
- Format: XML with id references (`<client id="1">`), a save option main already supports; fixtures taken from upstream (CC-04..08) keep their original format and only had their feed switched to `MANUAL`.
- Expected values per case and per compared field are in `docs/corner-cases.json` (`compare[]`, with `oracle` = `upstream-test`, `upstream-engine` or `hand`). `CornerCaseExpectedValuesTest` recomputes them with upstream's engine and fails if a file and its expected values disagree.
