-- Schema fixture for disposable integration-test databases.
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

CREATE INDEX IF NOT EXISTS daily_job_match_delivery_pending_idx
    ON public.daily_job_match_delivery (available_at)
    WHERE status = 'PENDING';

ALTER TABLE public.daily_job_match_delivery ENABLE ROW LEVEL SECURITY;
