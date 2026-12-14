-- Preserve each source generation so delayed retries cannot resurrect a retired reference.
ALTER TABLE physical_media_refs ADD (retired NUMBER(1) DEFAULT 0 NOT NULL);
ALTER TABLE physical_media_refs ADD CONSTRAINT ck_pmr_retired CHECK (retired IN (0, 1));
CREATE INDEX idx_pmr_object_retired ON physical_media_refs (object_hash, retired);
