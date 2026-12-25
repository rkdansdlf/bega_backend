package com.example.mate.controller;

import com.example.common.web.AuthenticatedUserIds;
import com.example.mate.dto.ApplicationCancelPreviewResponse;
import com.example.mate.entity.CancelReasonType;
import com.example.mate.service.CancelRefundPreviewService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/applications")
@RequiredArgsConstructor
public class ApplicationCancelPreviewController {

    private final CancelRefundPreviewService cancelRefundPreviewService;

    @GetMapping("/{applicationId}/cancel-preview")
    public ResponseEntity<ApplicationCancelPreviewResponse> previewCancellation(
            @PathVariable Long applicationId,
            @RequestParam(defaultValue = "BUYER_CHANGED_MIND") CancelReasonType cancelReasonType,
            @AuthenticationPrincipal Long userId) {
        ApplicationCancelPreviewResponse preview = cancelRefundPreviewService.preview(
                applicationId,
                AuthenticatedUserIds.require(userId),
                cancelReasonType);
        return ResponseEntity.ok(preview);
    }
}
