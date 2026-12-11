-- Utility functions
CREATE ALIAS code_point_length DETERMINISTIC
    FOR 'app.accrescent.server.adapters.driven.datastore2.vertx.MemoryDataStore.codePointLength';

-- Organizations and users
--
-- Organizations and users have a strict one-to-one relationship
CREATE TABLE organizations (
    id varchar PRIMARY KEY,
    owner_user_id varchar,
    create_time timestamp with time zone NOT NULL
);
CREATE TABLE users (
    id varchar PRIMARY KEY,
    organization_id varchar NOT NULL UNIQUE REFERENCES organizations(id),
    create_time timestamp with time zone NOT NULL,
    github_user_id bigint NOT NULL UNIQUE,
    UNIQUE (id, organization_id)
);
ALTER TABLE organizations
    ADD CONSTRAINT fk_organizations_owner
    FOREIGN KEY (owner_user_id, id) REFERENCES users(id, organization_id);

-- Sessions
CREATE TABLE sessions (
    id_hash varbinary PRIMARY KEY CHECK (octet_length(id_hash) = 32),
    user_id varchar NOT NULL REFERENCES users(id),
    create_time timestamp with time zone NOT NULL,
    expire_time timestamp with time zone NOT NULL,
    CHECK (expire_time > create_time)
);

-- App drafts
CREATE TABLE app_drafts (
    id varchar PRIMARY KEY,
    organization_id varchar NOT NULL REFERENCES organizations(id),
    create_time timestamp with time zone NOT NULL
);
CREATE TABLE app_draft_listing_texts (
    app_draft_id varchar PRIMARY KEY REFERENCES app_drafts(id) ON DELETE CASCADE,
    name varchar NOT NULL CHECK (code_point_length(name) BETWEEN 1 AND 30),
    short_description varchar NOT NULL
        CHECK (code_point_length(short_description) BETWEEN 1 AND 80),
    -- This method of combining the listing text's name and short description is injective - which
    -- is necessary to avoid accidental collisions - because of the length prefixes
    etag varchar GENERATED ALWAYS AS (RAWTOHEX(HASH(
        'SHA-256',
        CHAR_LENGTH(name) || ':' || name
            || CHAR_LENGTH(short_description) || ':' || short_description
    )))
);

-- Blobs
CREATE TABLE blobs (
    id varchar PRIMARY KEY,
    create_time timestamp with time zone NOT NULL,
    service varchar NOT NULL CHECK (service IN ('gcs', 'local')),
    bucket_name varchar NOT NULL CHECK (octet_length(bucket_name) BETWEEN 1 AND 256),
    object_key varchar NOT NULL CHECK (octet_length(object_key) BETWEEN 1 AND 1024),
    status varchar NOT NULL CHECK (status IN ('pending', 'committed')),
    app_draft_icon_upload_id varchar,
    icon_app_draft_id varchar,
    UNIQUE (service, bucket_name, object_key),
    UNIQUE (id, app_draft_icon_upload_id),
    UNIQUE (id, icon_app_draft_id),
    CHECK ((status = 'pending') = (app_draft_icon_upload_id IS NOT NULL)),
    CHECK ((status = 'committed') = (icon_app_draft_id IS NOT NULL))
);

-- App draft icons and their uploads
CREATE TABLE app_draft_icon_uploads (
    id varchar PRIMARY KEY,
    app_draft_id varchar NOT NULL UNIQUE REFERENCES app_drafts(id),
    create_time timestamp with time zone NOT NULL,
    source_service varchar NOT NULL CHECK (source_service IN ('gcs', 'local')),
    source_bucket_name varchar NOT NULL CHECK (octet_length(source_bucket_name) BETWEEN 1 AND 256),
    source_object_key varchar NOT NULL CHECK (octet_length(source_object_key) BETWEEN 1 AND 1024),
    destination_blob_id varchar,
    result varchar CHECK (result IN (
        'succeeded',
        'invalid_png',
        'invalid_image_dimensions'
    )),
    UNIQUE (source_service, source_bucket_name, source_object_key),
    -- Pending uploads own exactly one destination blob, and completed uploads own none since
    -- completing an upload releases its blob
    CHECK ((result IS NULL) = (destination_blob_id IS NOT NULL)),
    -- The owned blob must reference this upload back. The blob's own constraints then guarantee
    -- it's pending since only pending blobs can be owned by an upload.
    FOREIGN KEY (destination_blob_id, id) REFERENCES blobs(id, app_draft_icon_upload_id)
);
CREATE TABLE app_draft_icons (
    app_draft_id varchar PRIMARY KEY REFERENCES app_drafts(id),
    blob_id varchar NOT NULL UNIQUE,
    sha256 varbinary NOT NULL CHECK (octet_length(sha256) = 32),
    etag varchar GENERATED ALWAYS AS (RAWTOHEX(sha256)),
    -- The owned blob must reference this icon back. The blob's own constraints then guarantee it's
    -- committed since only committed blobs can be owned by an icon.
    FOREIGN KEY (blob_id, app_draft_id) REFERENCES blobs(id, icon_app_draft_id)
);
