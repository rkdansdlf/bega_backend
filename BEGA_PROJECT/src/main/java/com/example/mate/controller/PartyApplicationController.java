package com.example.mate.controller;

import com.example.common.web.AuthenticatedUserIds;
import com.example.common.exception.BadRequestBusinessException;
import com.example.mate.dto.PartyApplicationDTO;
import com.example.mate.service.PartyApplicationService;
import jakarta.validation.Valid;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/applications")
@RequiredArgsConstructor
public class PartyApplicationController {

    private final PartyApplicationService applicationService;

    // 신청 생성 — applicantId는 인증 principal에서 파생
    @PostMapping
    public ResponseEntity<PartyApplicationDTO.Response> createApplication(
            @Valid @RequestBody PartyApplicationDTO.Request request,
            @AuthenticationPrincipal Long userId) {
        Long authenticatedUserId = AuthenticatedUserIds.require(userId);
        PartyApplicationDTO.Response response = applicationService.createApplication(request, authenticatedUserId);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    // 파티별 신청 목록 조회
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK",
                    content = @Content(schema = @Schema(implementation = PartyApplicationDTO.PageResponse.class))),
            @ApiResponse(responseCode = "400", description = "page 또는 size가 허용 범위를 벗어났습니다.",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class)))
    })
    @GetMapping("/party/{partyId}")
    public ResponseEntity<PartyApplicationDTO.PageResponse> getApplicationsByPartyId(
            @PathVariable Long partyId,
            @AuthenticationPrincipal Long userId,
            @Parameter(description = "Zero-based page index; must be 0 or greater", example = "0", schema = @Schema(type = "integer", format = "int32", minimum = "0", defaultValue = "0"))
            @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Page size from 1 to 100; defaults to 30", example = "30", schema = @Schema(type = "integer", format = "int32", minimum = "1", maximum = "100", defaultValue = "30"))
            @RequestParam(defaultValue = "30") int size) {
        PartyApplicationDTO.PageResponse applications = applicationService.getApplicationsByPartyId(
                partyId,
                AuthenticatedUserIds.require(userId),
                applicationPageable(page, size));
        return ResponseEntity.ok(applications);
    }

    // 특정 파티에 대한 내 신청 단건 조회
    @GetMapping("/party/{partyId}/mine")
    public ResponseEntity<PartyApplicationDTO.Response> getMyApplicationByPartyId(
            @PathVariable Long partyId,
            @AuthenticationPrincipal Long userId) {
        PartyApplicationDTO.Response application = applicationService.getMyApplicationByPartyId(
                partyId,
                AuthenticatedUserIds.require(userId));
        return ResponseEntity.ok(application);
    }

    // 내 신청 목록 조회 (로그인 사용자 기준)
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK",
                    content = @Content(schema = @Schema(implementation = PartyApplicationDTO.PageResponse.class))),
            @ApiResponse(responseCode = "400", description = "page 또는 size가 허용 범위를 벗어났습니다.",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class)))
    })
    @GetMapping("/my")
    public ResponseEntity<PartyApplicationDTO.PageResponse> getMyApplications(
            @AuthenticationPrincipal Long userId,
            @Parameter(description = "Zero-based page index; must be 0 or greater", example = "0", schema = @Schema(type = "integer", format = "int32", minimum = "0", defaultValue = "0"))
            @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Page size from 1 to 100; defaults to 30", example = "30", schema = @Schema(type = "integer", format = "int32", minimum = "1", maximum = "100", defaultValue = "30"))
            @RequestParam(defaultValue = "30") int size) {
        PartyApplicationDTO.PageResponse applications = applicationService.getMyApplications(
                AuthenticatedUserIds.require(userId), applicationPageable(page, size));
        return ResponseEntity.ok(applications);
    }

    // 대기중인 신청 목록 조회 (호스트 전용)
    @PreAuthorize("isAuthenticated()")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK",
                    content = @Content(schema = @Schema(implementation = PartyApplicationDTO.PageResponse.class))),
            @ApiResponse(responseCode = "400", description = "page 또는 size가 허용 범위를 벗어났습니다.",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class)))
    })
    @GetMapping("/party/{partyId}/pending")
    public ResponseEntity<PartyApplicationDTO.PageResponse> getPendingApplications(
            @PathVariable Long partyId,
            @AuthenticationPrincipal Long userId,
            @Parameter(description = "Zero-based page index; must be 0 or greater", example = "0", schema = @Schema(type = "integer", format = "int32", minimum = "0", defaultValue = "0"))
            @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Page size from 1 to 100; defaults to 30", example = "30", schema = @Schema(type = "integer", format = "int32", minimum = "1", maximum = "100", defaultValue = "30"))
            @RequestParam(defaultValue = "30") int size) {
        PartyApplicationDTO.PageResponse applications = applicationService.getPendingApplications(
                partyId,
                AuthenticatedUserIds.require(userId), applicationPageable(page, size));
        return ResponseEntity.ok(applications);
    }

    // 승인된 신청 목록 조회 (호스트 전용)
    @PreAuthorize("isAuthenticated()")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK",
                    content = @Content(schema = @Schema(implementation = PartyApplicationDTO.PageResponse.class))),
            @ApiResponse(responseCode = "400", description = "page 또는 size가 허용 범위를 벗어났습니다.",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class)))
    })
    @GetMapping("/party/{partyId}/approved")
    public ResponseEntity<PartyApplicationDTO.PageResponse> getApprovedApplications(
            @PathVariable Long partyId,
            @AuthenticationPrincipal Long userId,
            @Parameter(description = "Zero-based page index; must be 0 or greater", example = "0", schema = @Schema(type = "integer", format = "int32", minimum = "0", defaultValue = "0"))
            @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Page size from 1 to 100; defaults to 30", example = "30", schema = @Schema(type = "integer", format = "int32", minimum = "1", maximum = "100", defaultValue = "30"))
            @RequestParam(defaultValue = "30") int size) {
        PartyApplicationDTO.PageResponse applications = applicationService.getApprovedApplications(
                partyId,
                AuthenticatedUserIds.require(userId), applicationPageable(page, size));
        return ResponseEntity.ok(applications);
    }

    // 거절된 신청 목록 조회 (호스트 전용)
    @PreAuthorize("isAuthenticated()")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "OK",
                    content = @Content(schema = @Schema(implementation = PartyApplicationDTO.PageResponse.class))),
            @ApiResponse(responseCode = "400", description = "page 또는 size가 허용 범위를 벗어났습니다.",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class)))
    })
    @GetMapping("/party/{partyId}/rejected")
    public ResponseEntity<PartyApplicationDTO.PageResponse> getRejectedApplications(
            @PathVariable Long partyId,
            @AuthenticationPrincipal Long userId,
            @Parameter(description = "Zero-based page index; must be 0 or greater", example = "0", schema = @Schema(type = "integer", format = "int32", minimum = "0", defaultValue = "0"))
            @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Page size from 1 to 100; defaults to 30", example = "30", schema = @Schema(type = "integer", format = "int32", minimum = "1", maximum = "100", defaultValue = "30"))
            @RequestParam(defaultValue = "30") int size) {
        PartyApplicationDTO.PageResponse applications = applicationService.getRejectedApplications(
                partyId,
                AuthenticatedUserIds.require(userId), applicationPageable(page, size));
        return ResponseEntity.ok(applications);
    }

    // 신청 승인
    @PostMapping("/{applicationId}/approve")
    public ResponseEntity<PartyApplicationDTO.Response> approveApplication(
            @PathVariable Long applicationId,
            @AuthenticationPrincipal Long userId) {
        PartyApplicationDTO.Response response = applicationService.approveApplication(applicationId, AuthenticatedUserIds.require(userId));
        return ResponseEntity.ok(response);
    }

    // 신청 거절
    @PostMapping("/{applicationId}/reject")
    public ResponseEntity<PartyApplicationDTO.Response> rejectApplication(
            @PathVariable Long applicationId,
            @AuthenticationPrincipal Long userId) {
        PartyApplicationDTO.Response response = applicationService.rejectApplication(applicationId, AuthenticatedUserIds.require(userId));
        return ResponseEntity.ok(response);
    }

    // 신청 취소 — applicantId는 인증 principal에서 파생
    @PostMapping("/{applicationId}/cancel")
    public ResponseEntity<PartyApplicationDTO.CancelResponse> cancelApplicationWithReason(
            @PathVariable Long applicationId,
            @Valid @RequestBody(required = false) PartyApplicationDTO.CancelRequest request,
            @AuthenticationPrincipal Long userId) {
        PartyApplicationDTO.CancelRequest cancelRequest = request != null
                ? request
                : PartyApplicationDTO.CancelRequest.builder().build();
        PartyApplicationDTO.CancelResponse response = applicationService.cancelApplication(
                applicationId,
                AuthenticatedUserIds.require(userId),
                cancelRequest);
        return ResponseEntity.ok(response);
    }

    @DeleteMapping("/{applicationId}")
    public ResponseEntity<Void> cancelApplication(
            @PathVariable Long applicationId,
            @AuthenticationPrincipal Long userId) {
        applicationService.cancelApplication(applicationId, AuthenticatedUserIds.require(userId));
        return ResponseEntity.noContent().build();
    }

    private Pageable applicationPageable(int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new BadRequestBusinessException("INVALID_APPLICATION_PAGE", "page는 0 이상, size는 1~100 범위여야 합니다.");
        }
        return PageRequest.of(page, size, Sort.by(Sort.Order.desc("id")));
    }
}
