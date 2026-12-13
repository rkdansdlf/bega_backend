-- Shared storage objects can be referenced by multiple reported images; uniqueness belongs to each image row.
DROP INDEX uq_report_evidence_media_live_path;

CREATE UNIQUE INDEX uq_report_evidence_media_live_image
    ON report_evidence_media_retention (CASE WHEN status <> 'RESOLVED_RESTORED' THEN post_image_id END);
