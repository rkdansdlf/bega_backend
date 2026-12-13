package com.example.cheerboard.dto;

import com.example.cheerboard.domain.ReportReason;
import jakarta.validation.constraints.Size;

public record ReportRequest(
        ReportReason reason,
        String description,
        String sourceUrl,
        Boolean hasRightEvidence,
        String license,
        String ownerContact,
        String requestedReason,
        String requestedAction,
        @Size(max = 1024) String evidenceUrl) {
        public ReportRequest(ReportReason reason, String description) {
                this(reason, description, null, null, null, null, null, null, null);
        }
}
