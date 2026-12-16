-- Reusable domain types

CREATE DOMAIN stable_text
AS text
-- We must use a stable collation for indexed text columns because otherwise collation upgrades can
-- result in corrupt indexes. As per
-- https://www.postgresql.org/docs/18/collation.html#COLLATION-MANAGING-STANDARD, ucs_basic gives
-- the strongest stability guarantee of "stable across all versions", so we use that. It is the
-- safest default in case we add an index to columns later.
COLLATE "ucs_basic";

-- Organizations and users
--
-- Organizations and users have a strict one-to-one relationship.
CREATE TABLE organizations (
    id stable_text PRIMARY KEY,
    owner_user_id stable_text NOT NULL UNIQUE,
    create_time timestamp with time zone NOT NULL
);
CREATE TABLE users (
    id stable_text PRIMARY KEY,
    organization_id stable_text NOT NULL UNIQUE REFERENCES organizations(id),
    create_time timestamp with time zone NOT NULL,
    github_user_id bigint NOT NULL UNIQUE,
    UNIQUE (id, organization_id)
);
ALTER TABLE organizations
    ADD CONSTRAINT fk_organizations_owner
    FOREIGN KEY (owner_user_id, id) REFERENCES users(id, organization_id);

-- Sessions
CREATE TABLE sessions (
    id_hash bytea PRIMARY KEY CHECK (octet_length(id_hash) = 32),
    user_id stable_text NOT NULL REFERENCES users(id),
    create_time timestamp with time zone NOT NULL,
    expire_time timestamp with time zone NOT NULL,
    CHECK (expire_time > create_time)
);

-- App drafts
CREATE TABLE app_drafts (
    id stable_text PRIMARY KEY,
    organization_id stable_text NOT NULL REFERENCES organizations(id),
    create_time timestamp with time zone NOT NULL
);
CREATE TABLE app_draft_listing_texts (
    app_draft_id stable_text PRIMARY KEY REFERENCES app_drafts(id) ON DELETE CASCADE,
    -- Use the expansion of stable_text for these columns instead of stable_text directly since
    -- virtual generated columns can't use or reference columns using user-defined types in
    -- PostgreSQL 18 (see https://www.postgresql.org/docs/18/ddl-generated-columns.html)
    name text COLLATE "ucs_basic" NOT NULL CHECK (char_length(name) BETWEEN 1 AND 30),
    short_description text COLLATE "ucs_basic" NOT NULL
        CHECK (char_length(short_description) BETWEEN 1 AND 80),
    -- This method of combining the listing text's name and short description is injective - which
    -- is necessary to avoid accidental collisions - since the text type cannot contain NULL bytes
    etag text COLLATE "ucs_basic" GENERATED ALWAYS AS (encode(
        sha256(
            decode(replace(name, '\', '\\'), 'escape')
            || '\x00'::bytea
            || decode(replace(short_description, '\', '\\'), 'escape')
        ),
        'base64')
    )
);

-- Blobs
CREATE TABLE blobs (
    id stable_text PRIMARY KEY,
    create_time timestamp with time zone NOT NULL,
    service stable_text NOT NULL CHECK (service IN ('gcs', 'local')),
    bucket_name stable_text NOT NULL CHECK (octet_length(bucket_name) BETWEEN 1 AND 256),
    object_key stable_text NOT NULL CHECK (octet_length(object_key) BETWEEN 1 AND 1024),
    status stable_text NOT NULL CHECK (status IN ('pending', 'committed')),
    app_draft_icon_upload_id stable_text,
    icon_app_draft_id stable_text,
    UNIQUE (service, bucket_name, object_key),
    UNIQUE (id, app_draft_icon_upload_id),
    UNIQUE (id, icon_app_draft_id),
    CHECK ((status = 'pending') = (app_draft_icon_upload_id IS NOT NULL)),
    CHECK ((status = 'committed') = (icon_app_draft_id IS NOT NULL))
);

-- App draft icons and their uploads
CREATE TABLE app_draft_icon_uploads (
    id stable_text PRIMARY KEY,
    app_draft_id stable_text NOT NULL UNIQUE REFERENCES app_drafts(id),
    create_time timestamp with time zone NOT NULL,
    source_service stable_text NOT NULL CHECK (source_service IN ('gcs', 'local')),
    source_bucket_name stable_text NOT NULL
        CHECK (octet_length(source_bucket_name) BETWEEN 1 AND 256),
    source_object_key stable_text NOT NULL
        CHECK (octet_length(source_object_key) BETWEEN 1 AND 1024),
    destination_blob_id stable_text,
    result stable_text CHECK (result IN (
        'succeeded',
        'invalid_png',
        'invalid_image_dimensions'
    )),
    UNIQUE (source_service, source_bucket_name, source_object_key),
    UNIQUE (id, destination_blob_id),
    -- Pending uploads own exactly one destination blob, and completed uploads own none since
    -- completing an upload releases its blob
    CHECK ((result IS NULL) = (destination_blob_id IS NOT NULL)),
    -- The owned blob must reference this upload back. The blob's own constraints then guarantee
    -- it's pending since only pending blobs can be owned by an upload.
    FOREIGN KEY (destination_blob_id, id) REFERENCES blobs(id, app_draft_icon_upload_id)
);
CREATE TABLE app_draft_icons (
    app_draft_id stable_text PRIMARY KEY REFERENCES app_drafts(id),
    blob_id stable_text NOT NULL UNIQUE,
    sha256 bytea NOT NULL CHECK (octet_length(sha256) = 32),
    -- Use the expansion of stable_text for this column instead of stable_text directly since
    -- virtual generated columns can't use columns using user-defined types in PostgreSQL 18 (see
    -- https://www.postgresql.org/docs/18/ddl-generated-columns.html)
    etag text COLLATE "ucs_basic" GENERATED ALWAYS AS (encode(sha256, 'base64')),
    UNIQUE (app_draft_id, blob_id),
    -- The owned blob must reference this icon back. The blob's own constraints then guarantee it's
    -- committed since only committed blobs can be owned by an icon.
    FOREIGN KEY (blob_id, app_draft_id) REFERENCES blobs(id, icon_app_draft_id)
);
-- Ensure a pending blob's owning upload 1) exists and 2) owns this blob
ALTER TABLE blobs
    ADD CONSTRAINT blobs_app_draft_icon_upload_fk
    FOREIGN KEY (app_draft_icon_upload_id, id)
    REFERENCES app_draft_icon_uploads(id, destination_blob_id);
-- Ensure a committed blob's owning icon 1) exists and 2) owns this blob
ALTER TABLE blobs
    ADD CONSTRAINT blobs_icon_app_draft_fk
    FOREIGN KEY (icon_app_draft_id, id)
    REFERENCES app_draft_icons(app_draft_id, blob_id);
