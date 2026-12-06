# First library indexing on clean installations

Updated 2026-12-05.

## Cause

`GET /api/admin/index` treated an empty `analysis_jobs` table as `404 No analysis job has been run`. The Administration page loaded the members and indexing modules together with `Promise.all`, then replaced the whole page with an error state when either request failed. A newly provisioned Owner therefore had no way to start the first scan.

## Changes

- The index status endpoint now returns HTTP 200 with a derived `IDLE` DTO when there is no saved analysis job. The DTO has zero counters and no ID or timestamps; no placeholder row is inserted.
- Existing jobs keep their persisted status, counters, errors and timestamps. Database and authorization failures still follow the normal error path.
- The Administration page loads member and indexing data independently. An error in one section is shown inline and does not hide the other section.
- The initial state shows zero progress and keeps the first indexing action available. The action is temporarily disabled only if the status request itself failed, so the page does not create duplicate jobs while the current state is unknown.
- The API contract and local operations guide describe the clean-install state.

## Regression coverage

`IndexJobInitialStateTest` verifies the zeroed `IDLE` DTO, that reading an empty analysis table inserts no row, and that a subsequent real `QUEUED` row is returned normally. Its PostgreSQL integration case uses a temporary table shadowing `analysis_jobs` and requires a test database URL; it does not alter persistent application data.

## Fresh-database validation

The complete flow was exercised against an isolated, newly initialized PostgreSQL/pgvector database and a separate application container. The production database, prior local application containers and user music library were not used or changed.

- Database migrations completed; the fresh database had no tracks, analysis jobs or vectors.
- The interactive Owner provision command completed, and the Owner login returned HTTP 200.
- The authenticated initial `GET /api/admin/index` returned HTTP 200 with `status: IDLE` and zero counters. The analysis table still had zero rows.
- The Owner started the scan through the actual API/UI. A real queued job was persisted and the initial analysis ran using the original ONNX model.
- In a separate browser fixture, the UI scanned 25 generated WAV files. The job finished `COMPLETED` with `total=25`, `processed=25`, `metadata_processed=25`, `succeeded=25`, `failed=0`; PostgreSQL contained 25 tracks and 25 audio vectors.
- Chromium headless observed the UI status sequence `Na fila → Analisando → Concluída` and 10 polling requests to the status endpoint during processing.
- A controlled HTTP 503 on the indexing status endpoint rendered an inline indexing error while the Members section remained visible and usable.

## Build and tests

- `npm run build` passed.
- The Docker multi-stage image build passed, including the frontend, native ONNX operator, backend and packaging stages.
- Backend tests passed in the JDK container: 16 tests, 0 failures, 0 errors, 0 skipped; the new regression test contributed 2 tests.
- `git diff --check` passed.
- Running Gradle directly on the development host was unavailable because its installed OpenJDK 25 lacked the `JAVA_COMPILER` component. The same test suite and image build succeeded in the repository's JDK container.

No production deploy or commit was performed.
