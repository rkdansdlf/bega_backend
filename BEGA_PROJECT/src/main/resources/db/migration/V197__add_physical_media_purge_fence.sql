ALTER TABLE physical_media_objects ADD (purge_fence_state VARCHAR2(16) DEFAULT 'UNKNOWN' NOT NULL);
ALTER TABLE physical_media_objects ADD CONSTRAINT ck_pmo_purge_fence
    CHECK (purge_fence_state IN ('UNKNOWN', 'CLEAR', 'FENCED'));
