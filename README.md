# FieldVisits

Offline-first Android app (Kotlin, Jetpack Compose, SQLite) for logging field shop visits with automatic sync and retry when signal returns.

## Overview

Built for the **Works Without Signal** take-home: field agents visit small shops throughout the day where mobile signal comes and goes. Every visit is written to local SQLite storage first so nothing is lost if the network drops or the app restarts, and pending items sync automatically when connectivity returns.

## Features

- **Today's Visits screen:** Displays today's logged visits with shop name, outcome, timestamp, note, optional shop-front photo preview, a live `Online` / `Offline` connectivity chip (via `ConnectivityManager`), and per-visit sync status (`Pending`, `Syncing...`, `Synced`, `Retry`).
- **Log Visit screen:** Form to record a visit with required shop name, outcome chips (`Interested`, `Follow-up`, `Not Interested`, `Shop Closed`), optional note, and optional shop-front photo capture via `FileProvider`.
- **Offline persistence:** Stores visits and photo file paths locally in SQLite (`field_visits.db`) so records survive force-close and restart.
- **Sync & retry:** `SyncEngine` uploads unsynced visits through a `FakeSyncApi` local stub (with a dummy stub token and real device connectivity checks via `AndroidNetworkChecker`), retries failed attempts with backoff, surfaces failure counts, and supports manual retry or automatic retry when signal returns.
- **Unit test:** `SyncEngineTest` verifies that an offline visit is persisted as `FAILED` after retries and transitions to `SYNCED` once connectivity returns.

## How to Run

### Run unit tests
```bash
./gradlew test
