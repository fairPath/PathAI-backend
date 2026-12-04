-- Schema fixture for disposable integration-test databases.
CREATE SCHEMA IF NOT EXISTS extensions;
CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA extensions;

ALTER TABLE public.users
    ADD COLUMN IF NOT EXISTS daily_job_match_enabled boolean NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS daily_job_match_enabled_at timestamptz;

CREATE TABLE IF NOT EXISTS public.daily_job_match_delivery (
    user_id uuid NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    delivery_date date NOT NULL,
    kind text NOT NULL CHECK (kind IN ('IMMEDIATE', 'SCHEDULED')),
    available_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    status text NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'SENT', 'FAILED', 'CANCELED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    PRIMARY KEY (user_id, delivery_date, kind)
);

ALTER TABLE public.daily_job_match_delivery ADD COLUMN IF NOT EXISTS message_payload jsonb;

CREATE INDEX IF NOT EXISTS daily_job_match_delivery_pending_idx
    ON public.daily_job_match_delivery (available_at)
    WHERE status = 'PENDING';

CREATE TABLE IF NOT EXISTS public.daily_job_match_criteria (
    user_id uuid PRIMARY KEY REFERENCES public.users(id) ON DELETE CASCADE,
    salary text NOT NULL DEFAULT '',
    location text NOT NULL DEFAULT '',
    radius_miles integer
);

ALTER TABLE public.daily_job_match_criteria
    DROP CONSTRAINT IF EXISTS daily_job_match_criteria_present_check,
    DROP CONSTRAINT IF EXISTS daily_job_match_criteria_salary_values_check,
    DROP CONSTRAINT IF EXISTS daily_job_match_criteria_radius_check,
    ADD COLUMN IF NOT EXISTS salary text NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS location text NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS radius_miles integer,
    DROP COLUMN IF EXISTS role,
    DROP COLUMN IF EXISTS keyword,
    DROP COLUMN IF EXISTS ai_search_terms;

ALTER TABLE public.daily_job_match_criteria
    ADD CONSTRAINT daily_job_match_criteria_salary_values_check CHECK (
        salary IN ('', '$40k+', '$60k+', '$80k+', '$100k+', '$120k+', '$140k+', '$160k+', '$180k+')
    ),
    ADD CONSTRAINT daily_job_match_criteria_radius_check CHECK (
        (location = '' AND radius_miles IS NULL)
        OR (location <> '' AND radius_miles IS NOT NULL AND radius_miles IN (5, 10, 25, 50, 100))
    ),
    ADD CONSTRAINT daily_job_match_criteria_present_check
        CHECK (salary <> '' OR btrim(location) <> '') NOT VALID;

CREATE TABLE IF NOT EXISTS public.daily_job_match_inventory (
    job_id text PRIMARY KEY,
    title text NOT NULL,
    company text NOT NULL,
    location text NOT NULL,
    listing_url text NOT NULL,
    description text NOT NULL,
    salary_min double precision,
    salary_max double precision,
    posted_at timestamptz NOT NULL,
    expires_at timestamptz,
    embedding_model text NOT NULL,
    embedding extensions.vector(1536) NOT NULL
);

CREATE TABLE IF NOT EXISTS public.daily_job_match_search (
    search_key text PRIMARY KEY,
    refreshed_at timestamptz NOT NULL
);

ALTER TABLE public.daily_job_match_search
    ADD COLUMN IF NOT EXISTS refresh_started_at timestamptz,
    ADD COLUMN IF NOT EXISTS full_refresh_started_at timestamptz;

CREATE TABLE IF NOT EXISTS public.daily_job_match_search_listing (
    search_key text NOT NULL REFERENCES public.daily_job_match_search(search_key) ON DELETE CASCADE,
    job_id text NOT NULL REFERENCES public.daily_job_match_inventory(job_id) ON DELETE CASCADE,
    PRIMARY KEY (search_key, job_id)
);

ALTER TABLE public.daily_job_match_search_listing
    ADD COLUMN IF NOT EXISTS latitude double precision,
    ADD COLUMN IF NOT EXISTS longitude double precision,
    ADD COLUMN IF NOT EXISTS fully_remote boolean NOT NULL DEFAULT false,
    ADD COLUMN IF NOT EXISTS expires_at timestamptz;

CREATE INDEX IF NOT EXISTS daily_job_match_search_listing_job_idx
    ON public.daily_job_match_search_listing (job_id);

CREATE TABLE IF NOT EXISTS public.daily_job_match_emailed_job (
    user_id uuid NOT NULL REFERENCES public.users(id) ON DELETE CASCADE,
    job_id text NOT NULL,
    PRIMARY KEY (user_id, job_id)
);

ALTER TABLE public.daily_job_match_delivery ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.daily_job_match_criteria ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.daily_job_match_inventory ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.daily_job_match_search ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.daily_job_match_search_listing ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.daily_job_match_emailed_job ENABLE ROW LEVEL SECURITY;
