BEGIN;
CREATE TABLE lawmis_public_event (
    event_id uuid PRIMARY KEY,
    kind text NOT NULL CHECK (kind IN ('HOME_VIEW', 'CATALOG_VIEW', 'DOCUMENT_VIEW', 'DOWNLOAD')),
    occurred_at timestamptz NOT NULL DEFAULT now(),
    law_id bigint,
    law_type text,
    attachment_id bigint,
    language text
);
CREATE INDEX lawmis_public_event_time_idx ON lawmis_public_event (occurred_at);
COMMIT;
