## Local development

FairPath Backend – Local AWS & Resume Upload Setup

This project integrates with AWS S3 for resume storage.
Locally, developers authenticate using AWS CLI profiles.

This README explains how to set up your local environment on Windows or macOS/Linux.

Prerequisites

Java 17

Gradle (wrapper included)

AWS account access

AWS CLI installed

1. Install AWS CLI
   macOS
   brew install awscli

Windows

Download from:
https://docs.aws.amazon.com/cli/latest/userguide/getting-started-install.html

Verify:

aws --version

2. Configure AWS CLI Profile (One-Time)

Each developer must configure their own AWS credentials locally.

aws configure --profile fairpath

Enter:

AWS Access Key ID

AWS Secret Access Key

Default region: us-east-2

Output format: json

This creates entries in:

~/.aws/credentials
~/.aws/config

3. Verify AWS Access (Required)

Run:

aws sts get-caller-identity --profile fairpath

Then verify S3 access:

aws s3 ls s3://fairpath-resumes-dev/resumes/ \
 --profile fairpath \
 --region us-east-2

If both commands succeed, AWS access is correctly configured.

4. Environment Configuration
   refer to .env.example -> create .env and fill out fields

   Resume Analysis calls the AI service (`fairPath-ai-service`), so `.env` also needs:
   - `FAIRPATH_AI_SERVICE_URL`, e.g. `http://localhost:8000`
   - `FAIRPATH_AI_INTERNAL_TOKEN`, which must equal `INTERNAL_TOKEN` in the AI service's environment

   Spring refuses to boot without them. These are the names the frontend used before analysis moved behind Spring; move the values from the frontend's env into this `.env`.

5. Running the Backend Locally

Option A (Recommended): Use provided scripts
Windows
.\scripts\run-dev.ps1

macOS / Linux
./scripts/run-dev.sh

These scripts:

export required AWS environment variables

start Spring via ./gradlew bootRun

Once the backend is running:

http://localhost:8080/ will be available

S3 Access test:
GET http://localhost:8080/api/aws/s3-test


## Saved-job match checks

Saving through `POST /saved-jobs/prepare` only persists the job. An explicit
`POST /saved-jobs/compare` with `{ jobId }` queues comparison and returns 202.
The JWT owner scopes every saved-job and active-resume lookup. Repeated clicks
while PENDING reuse the existing request; a later manual check creates a new request ID.

Both Analysis and comparison start their work after commit through `AiPools`, on
two independent bounded pools (`analysisExecutor`, `comparisonExecutor`): eight
threads and sixteen waiting slots each by default, never a scheduler thread. Configure
them with `fairpath.ai-pool.*`. A full pool fails the request at once with `AI_BUSY`
(retryable). That write runs on the small `busyWriteExecutor`; if it is full too,
the sweep times the row out. `AiRequestExecution.call` holds the shared one-retry policy. See
[Stuck work recovery](#stuck-work-recovery).

Each comparison claim resolves the latest ACTIVE resume and its live S3 key.
Request, lease and resume-version guards reject stale results. A changed resume
ends this request with `RESUME_CHANGED`; the user can request a new comparison.
The same request is reused for the single connection-level retry.

Both calls automatically retry only a refused connection or HTTP 503 without a
valid envelope, once after `fairpath.ai-service.retry-delay` (default 5 seconds).
Timeouts, typed provider errors, other statuses and result-storage failures do not
automatically replay inference. Manual retryability follows Analysis's original
stored-code policy: only `TEXT_NOT_EXTRACTABLE` and `FILE_UNREADABLE` are permanent.
Feature preconditions such as a missing active resume remain explicit errors.
User-session authentication and internal AI authentication remain separate.

`aiServiceRestClient` / `AiServiceErrors` share bounded safe error decoding and
outcome mapping. Valid `Retry-After` metadata is still decoded, but this restored
Analysis policy uses its original fixed delay and does not automatically retry
typed provider rate limits. The AI gateway still sets `store=False`.

The former comparison scheduler and durable three-attempt backoff are removed.
Events interrupted by a restart are not replayed: the stale-work sweep fails them
(see [Stuck work recovery](#stuck-work-recovery)). Comparison leases default to
300 seconds (`fairpath.comparison.processing-stale-after`) to cover two 120-second
calls plus the retry wait. The sweep fails an expired lease with `COMPARISON_TIMED_OUT`;
no inference is replayed. The DTO continues exposing status, error/retryability and version fields.

The UI polls pending jobs every two seconds. Permanent failures disable Check match
for that page session, with fixed error copy; refresh permits another deliberate attempt.
Only a user-session 401 redirects to login. Internal AI token failures use the
original Analysis INTERNAL_ERROR/manual-retry behavior and never redirect users.

Required backend environment: `FAIRPATH_AI_SERVICE_URL` and
`FAIRPATH_AI_INTERNAL_TOKEN` (matching AI `INTERNAL_TOKEN`), plus existing DB/JWT/AWS
settings. The AI bucket must match the active resume bucket.
`COMPARISON_WORKER_ENABLED` controls worker enablement.

Deploy the frontend, backend and AI service changes together. Hibernate's existing
`ddl-auto=update` adds nullable error/retryability/version/completion columns on
human-run startup. No migration scripts are included; agents never start the app
against the shared database.

`./gradlew test` uses disposable Testcontainers PostgreSQL and WireMock.
Tests cover save-only behavior, explicit comparison, ownership, permanent failures,
concurrent claims, lease recovery and stale-resume result fencing.

## Saved-job description storage

The complete description is stored in one PostgreSQL `job_description TEXT` column.
The API returns it unchanged as `jobDescription`; the worker sends that same full text
to the AI service. There is no application truncation or splitting. Adzuna's public search
API supplies a snippet of up to 500 characters, which is preserved in full.

Development uses an empty database with Hibernate schema updates enabled. No data
migration is required. The UI consumes one `jobDescription` string, and the AI service
accepts the complete description without the old 756-character limit.

## Stuck work recovery

Background AI work that never finishes (Spring restarted, an event was lost, a call
hung) is marked `FAILED` within minutes, so the user can retry. Ticket: fairPath-planning #59.

```text
Click (Analyze / Check match)
  └─ save the row PENDING + publish an event ─── commit
       └─ AFTER_COMMIT listener ─── AiPools.submitAnalysis / submitComparison
            ├─ pool has room → pool thread: claim (PROCESSING or a lease) → AiRequestExecution.call → guarded result
            └─ pool full     → row FAILED / AI_BUSY at once, written on busyWriteExecutor (1 thread, 100 waiting)

maintenanceScheduler (one thread per scheduled job)
  └─ SweepConfiguration.poll()   at startup, then every fairpath.maintenance.sweep-interval (1 min)
       └─ StaleWorkSweeper.sweep()   each target in its own transaction
            ├─ AnalysisSweepTarget   → AnalysisRepository.timeOutStale
            └─ ComparisonSweepTarget → JobComparisonQueue.timeOutStale
```

| Target | Stuck when | Measured from | Setting (default) | Code |
|---|---|---|---|---|
| Analysis | `PENDING` too long | `created_at` | `fairpath.analysis.pending-stale-after` (10 min) | `ANALYSIS_TIMED_OUT` |
| Analysis | `PROCESSING` too long | `started_at` | `fairpath.analysis.processing-stale-after` (5 min) | `ANALYSIS_TIMED_OUT` |
| Comparison | `PENDING` with no lease too long | `comparison_next_attempt_at` ¹ | `fairpath.comparison.pending-stale-after` (10 min) | `COMPARISON_TIMED_OUT` |
| Comparison | lease expired | `comparison_lease_until` | `fairpath.comparison.processing-stale-after` (300 s, the lease length) | `COMPARISON_TIMED_OUT` |

¹ Set when the comparison is requested, so editing the saved job doesn't restart the wait. Older rows
without it fall back to `updated_at`. The database clock judges both comparison rows.

**Boot checks.** Spring refuses to start if a `processing-stale-after` doesn't outlast the
slowest real call (2 × `read-timeout` + `retry-delay` = 245 s; `read-timeout` limits a whole
call, body included), or a `pending-stale-after`
doesn't outlast a full queue (ceil(queue ÷ threads) × 245 s = 490 s for 16 ÷ 8). The message
shows the sum and says which setting to change.

**Log lines to look for.**
- `Sweep timed out stale work target=analysis count=2`: the sweep failed stuck rows.
- `AI pool full, failing the row as busy feature=comparison correlation_id=…`: `AI_BUSY`.
- `Sweep failed target=… error_type=…`: one target's sweep failed; the others still ran.

**Two kinds of background work** (`fairpath-rules` rule 14):

| | User-triggered | Scheduled |
|---|---|---|
| Starts | after commit, through `AiPools` | an `@Scheduled` method on `config/XConfiguration` naming `maintenanceScheduler` |
| Runs on | `analysisExecutor` / `comparisonExecutor` (`AiPoolConfiguration`) | its own scheduler thread, or its own bounded pool |
| When busy | the row fails at once with `AI_BUSY` | the work stays in the database for the next poll |
| Examples | Analysis, job comparison | the sweep, account deletion, Daily Job Match |
| Adding one | a pool in `AiPoolConfiguration`, a `submit…` method in `AiPools`, and an `XSweepTarget` | an `XConfiguration` method, and `fairpath.maintenance.scheduler-threads` + 1 |

Scheduled jobs today: `SweepConfiguration.poll()` (1 min), `AccountDeletionConfiguration.poll()` (2 s),
`DailyJobMatchConfiguration.poll()` (2 s) and `DailyJobMatchConfiguration.refreshCatalog()` (1 min),
so `scheduler-threads=4`.

## Running tests

```
./gradlew test
```

Integration tests start a throwaway Postgres with Testcontainers, so a Docker daemon must be running (Docker Engine 25 or newer). They never read the local `.env` and never connect to Supabase.

Colima/OrbStack users: Testcontainers looks for `/var/run/docker.sock`. If your socket lives elsewhere, set it once for your machine in `~/.testcontainers.properties`, for example:

```
docker.host=unix:///Users/<you>/.orbstack/run/docker.sock
```

## Manual schema changes

`spring.jpa.hibernate.ddl-auto=update` creates new tables and nullable columns, but it cannot create partial indexes, widen enum CHECK constraints, or rename or drop anything. Those are run **by hand** in the Supabase SQL editor by a developer (never by an agent or a tool: `fairpath-rules` rule 7). The database is shared by dev and prod, so announce the change to the other developer first and log it here.

Integration tests provision equivalent schemas in disposable PostgreSQL. Test fixtures live under `src/test/resources/sql/`.

### 2026-11: one Analysis in flight per user (ticket #60)

Allows at most one `PENDING` or `PROCESSING` Analysis per user. A second concurrent Analyze fails and maps to `ANALYSIS_IN_PROGRESS`.

1. Check for rows that would block the index. Nothing sweeps stuck Analyses yet (ticket #59), so a row left `PENDING` or `PROCESSING` by a restart can exist. This must return no rows:

   ```sql
   SELECT user_id, count(*)
   FROM analysis
   WHERE status IN ('PENDING', 'PROCESSING')
   GROUP BY user_id
   HAVING count(*) > 1;
   ```

   If it returns rows, fail the stale ones first (this is real data, so look before running):

   ```sql
   UPDATE analysis SET status = 'FAILED', error_code = 'ANALYSIS_TIMED_OUT'
   WHERE status IN ('PENDING', 'PROCESSING') AND created_at < now() - interval '10 minutes';
   ```

2. Create the index:

   ```sql
   CREATE UNIQUE INDEX IF NOT EXISTS uq_analysis_one_in_flight_per_user
       ON analysis (user_id)
       WHERE status IN ('PENDING', 'PROCESSING');
   ```

The index name is also a constant in the code (`Analysis.ONE_IN_FLIGHT_INDEX`). If you rename the index, rename the constant too.

Until ticket #59 lands, a Spring restart in the middle of an Analysis leaves a row `PENDING` or `PROCESSING`. That user then cannot Analyze, replace or delete their Resume until the row is failed. The `UPDATE` above clears it.

Match results include `skillMatchScore`, `experienceMatchScore`, total `matchScore`, and
`resumeAdvice` (one or two brief sentences). The AI service computes the total from
a configured 50/50 average. All fields are cleared when a new check is requested.
Resume snapshot fields and S3 cleanup have been removed. This contract assumes the
owner clears/recreates the database schema; no migration or historical-data fallback is included.

### Account deletion

Before deploying the account deletion backend, run the provisioning SQL in the
backend PR in the shared Supabase SQL editor. It creates the queue and its
`due_at` index and backfills upload expirations for existing users. Deploy the
backend and frontend together.

The backend S3 role needs `s3:ListBucket` for the résumé prefixes and
`s3:DeleteObject` for their objects. Cleanup covers every object under
`resumes/{userId}/`. The queue retains the failure count and latest safe error
code for jobs that retry. The start notification is best effort and the queue
does not store the user's email address.

The résumé bucket CORS rule for browser PUTs must allow the `If-Match` header.
Presigned PUTs use this signed condition so an upload cannot recreate the résumé
after its object has been deleted. Before enabling deletion, retire older
backend instances that issued unconditional PUT URLs and let their active URLs
and accepted transfers drain. This feature assumes an unversioned résumé bucket.


### 2026-11-28: Daily Job Match

Provision or verify the schema in the [catalog schema setup](#2026-12-09-catalog-triggered-daily-job-match-backend-pr-46) below.

Set `OPENAI_EMBEDDING_MODEL` in Spring's environment, for example
`text-embedding-3-small`. Spring sends that model to the AI service for both
résumé and job embeddings. The model must return the configured
`embedding-dimensions`, which must match the catalog's `vector(1536)` columns.
`embedding-max-input-chars` sets the character limit for embedded text. A model
change triggers a full scan at the next refresh. Digest preparation retries if
the résumé embedding uses a different model or the published catalog has no
compatible vectors. A partial publication can retain older vectors, and ranking
only compares vectors from the configured model.

By default the catalog polls every minute from 7 a.m. until 11 a.m. Eastern using `catalog-time`,
`catalog-deadline` and `catalog-poll-interval`. An in-flight refresh can publish
after the deadline. Fresh and fallback digests can only be queued before the
deadline. Deliveries already queued follow their existing expiry and retry rules.
`catalog-max-attempts` defaults to two refresh attempts before considering the fallback.

After a partial publication, the next refresh scans the full configured listing-age
window so it can recover eligible jobs from pages the previous scan missed.

The catalog covers the New York area only, by design. Its default scope is New
York City within 100 miles. Use `fairpath.daily-job-match.catalog-location` and
`fairpath.daily-job-match.catalog-radius-miles` in `application.properties` to
change that coverage. A valid U.S. location preference can return zero matches
if its radius falls outside the catalog.

The catalog uses Adzuna title-only searches for software-engineering roles.
Set the comma-separated `fairpath.daily-job-match.catalog-title-keywords` list in
`application.properties`. Each phrase is searched with the configured location,
radius, and listing age. Catalog jobs must have one of the phrases in their title.
Changing the list starts a new catalog scope.

Keep `FAIRPATH_DAILY_JOB_MATCH_SCHEDULING_ENABLED=false` in local environments attached
to shared Supabase. Enable it on the deployment responsible for sending mail and set
`env` to the public frontend origin so email links open the deployed Settings page.
The poll and the catalog refresh run on the shared `maintenanceScheduler`, which has one thread per
scheduled job, so a refresh that takes minutes does not delay the sweep or account deletion. Emails
are sent on the separate `dailyJobMatchExecutor`, so a slow SMTP send holds no scheduler thread.

#### 2026-12-09: Catalog-triggered Daily Job Match (backend PR #46)

The catalog and delivery queue use `JdbcTemplate`, so Hibernate does not create
their tables. For a fresh database with the core `public.users` table and no
Daily Job Match tables, run this setup in the Supabase SQL Editor.

The existing delivery table in shared Supabase needs the `smtp_attempts` column
before deployment. Preparation and SMTP each get the configured retry limit.
[SQL for the existing table](https://github.com/fairPath/PathAI-backend/pull/46)

```sql
BEGIN;

CREATE SCHEMA IF NOT EXISTS extensions;
CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA extensions;

ALTER TABLE public.users
    ADD COLUMN IF NOT EXISTS daily_job_match_enabled boolean NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS daily_job_match_enabled_at timestamptz;

CREATE TABLE public.daily_job_match_delivery (
    user_id uuid NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    delivery_date date NOT NULL,
    kind text NOT NULL CHECK (kind IN ('IMMEDIATE', 'SCHEDULED')),
    available_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    status text NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'SENT', 'FAILED', 'CANCELED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    smtp_attempts integer NOT NULL DEFAULT 0 CHECK (smtp_attempts >= 0),
    message_payload jsonb,
    catalog_key text,
    handoff_started boolean NOT NULL DEFAULT false,
    retry_blocked boolean NOT NULL DEFAULT false,
    PRIMARY KEY (user_id, delivery_date, kind)
);

CREATE INDEX daily_job_match_delivery_pending_idx
    ON public.daily_job_match_delivery (available_at)
    WHERE status = 'PENDING';

CREATE TABLE public.daily_job_match_criteria (
    user_id uuid PRIMARY KEY REFERENCES public.users(id) ON DELETE CASCADE,
    salary text NOT NULL DEFAULT '',
    location text NOT NULL DEFAULT '',
    radius_miles integer,
    CONSTRAINT daily_job_match_criteria_salary_values_check CHECK (
        salary IN ('', '$40k+', '$60k+', '$80k+', '$100k+', '$120k+', '$140k+', '$160k+', '$180k+')
    ),
    CONSTRAINT daily_job_match_criteria_radius_check CHECK (
        (location = '' AND radius_miles IS NULL)
        OR (location <> '' AND radius_miles IS NOT NULL AND radius_miles IN (5, 10, 25, 50, 100))
    ),
    CONSTRAINT daily_job_match_criteria_present_check
        CHECK (salary <> '' OR btrim(location) <> '')
);

CREATE TABLE public.daily_job_match_inventory (
    job_id text PRIMARY KEY,
    title text NOT NULL,
    company text NOT NULL,
    location text NOT NULL,
    listing_url text NOT NULL,
    description text NOT NULL,
    salary_min double precision,
    salary_max double precision,
    posted_at timestamptz NOT NULL,
    latitude double precision,
    longitude double precision,
    fully_remote boolean NOT NULL DEFAULT false,
    embedding_model text NOT NULL,
    embedding extensions.vector(1536) NOT NULL
);

CREATE TABLE public.daily_job_match_search (
    search_key text PRIMARY KEY,
    refreshed_at timestamptz NOT NULL,
    refresh_started_at timestamptz,
    full_refresh_started_at timestamptz,
    refresh_attempts integer NOT NULL DEFAULT 0,
    refresh_done boolean NOT NULL DEFAULT false,
    retry_at timestamptz,
    claim_token uuid,
    claim_until timestamptz
);

CREATE TABLE public.daily_job_match_catalog_stage (
    LIKE public.daily_job_match_inventory INCLUDING DEFAULTS,
    search_key text NOT NULL REFERENCES public.daily_job_match_search(search_key) ON DELETE CASCADE,
    PRIMARY KEY (search_key, job_id)
);

ALTER TABLE public.daily_job_match_catalog_stage ALTER COLUMN embedding DROP NOT NULL;

CREATE TABLE public.daily_job_match_emailed_job (
    user_id uuid NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    job_id text NOT NULL,
    PRIMARY KEY (user_id, job_id)
);

ALTER TABLE public.daily_job_match_delivery ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.daily_job_match_criteria ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.daily_job_match_inventory ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.daily_job_match_search ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.daily_job_match_catalog_stage ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.daily_job_match_emailed_job ENABLE ROW LEVEL SECURITY;

COMMIT;
```
