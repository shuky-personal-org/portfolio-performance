# Upstream-sync notes (this file exists only on `upstream-sync`)

**Rule:** `docs/CANARY.md` is owned by `main`. Never edit it on `upstream-sync`; branch-specific notes go here. Sync PRs must be merged as merge commits, never squash or rebase. This file exists only on `upstream-sync`; do not add it to `main`.

## Batch 1 (PRs #63, #65)

- **IB Flex fixes (Tier 1 B):** each `FlexStatement` is parsed separately; multiple accounts can be imported at once; canceled trades are skipped or kept when unmatched; commission adjustments, dividend reversals (reported as failed items), thousand separators, time-zone date-times and extra date formats are handled. The fork keeps its Transfer rows and the Flex import targets taken from the request (`3a70ea2ca`).
- **Stability and speed (Tier 1 C):** `ConcurrentModificationException` fixes (investment plans, balance chart), safe trade-calendar holiday lookups, throttled view recalculation during price updates, HTTP connection reuse (gated behind an experiment), faster daily valuation, an unset `updatedAt` stays unset on protobuf save.
- **Tests:** CI job "Upstream stability tests" runs the upstream core/UI tests on pull requests into `upstream-sync`. Fork adaptation: `CAPITAL_GAINS + FOREX_CAPITAL_GAINS` equals upstream's expected unrealized totals (the fork only splits the forex part out).

## ECB cache move

The ECB exchange-rate cache lives in the state location, where an update cannot delete it. The fork's `ECB_DATA_DIR` override still wins. On promotion to `main`, stable's cache moves to the workspace volume (a one-time full download).

## Atomic saves (#66)

Merged from `main`: `ClientFactory.writeFile` writes a temp file, fsyncs, keeps `<name>.previous` and uses ATOMIC_MOVE; saves are serialized per file in pp-api; SIGTERM drains for 20 s.
