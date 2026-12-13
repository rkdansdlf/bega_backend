package com.example.mate.controller;

// Force IDE re-index

import com.example.common.web.AuthenticatedUserIds;
import com.example.mate.dto.PartyReviewDTO;
import com.example.mate.service.PartyReviewService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/reviews")
@RequiredArgsConstructor
public class PartyReviewController {

    private static final int MAX_HOST_REVIEW_PAGE = 100;

    private final PartyReviewService partyReviewService;

    /**
     * 리뷰 작성
     */
    @Operation(summary = "Mate review create")
    @ApiResponse(
            responseCode = "201",
            description = "Created",
            content = @Content(schema = @Schema(implementation = PartyReviewDTO.Response.class)))
    @PostMapping
    public ResponseEntity<PartyReviewDTO.Response> createReview(
            @RequestBody PartyReviewDTO.Request request,
            @AuthenticationPrincipal Long userId) {
        PartyReviewDTO.Response response = partyReviewService.createReview(request, AuthenticatedUserIds.require(userId));
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    /**
     * 파티별 리뷰 조회
     */
    @GetMapping("/party/{partyId}")
    public ResponseEntity<List<PartyReviewDTO.Response>> getReviewsByParty(
            @PathVariable Long partyId,
            @AuthenticationPrincipal Long userId) {
        List<PartyReviewDTO.Response> reviews = partyReviewService.getReviewsByParty(partyId, AuthenticatedUserIds.require(userId));
        return ResponseEntity.ok(reviews);
    }

    /**
     * 호스트(핸들)가 받은 전체 후기 조회 (공개)
     */
    @Operation(summary = "List host reviews")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Paged host reviews"),
            @ApiResponse(responseCode = "400", description = "page must be 0 to 100 and size must be 1 to 100"),
            @ApiResponse(responseCode = "429", description = "Public request rate limit exceeded")
    })
    @GetMapping("/host/{handle}")
    public ResponseEntity<Page<PartyReviewDTO.Response>> getReviewsByHost(
            @PathVariable String handle,
            @Parameter(description = "Zero-based page index from 0 to 100", schema = @Schema(type = "integer", format = "int32", minimum = "0", maximum = "100", defaultValue = "0"))
            @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Page size from 1 to 100; defaults to 30", schema = @Schema(type = "integer", format = "int32", minimum = "1", maximum = "100", defaultValue = "30"))
            @RequestParam(defaultValue = "30") int size) {
        if (page < 0 || page > MAX_HOST_REVIEW_PAGE || size < 1 || size > 100) {
            throw new IllegalArgumentException("page must be between 0 and 100 and size must be between 1 and 100");
        }
        Sort sort = Sort.by(Sort.Direction.DESC, "createdAt")
                .and(Sort.by(Sort.Direction.DESC, "id"));
        Pageable pageable = PageRequest.of(page, size, sort);
        return ResponseEntity.ok(partyReviewService.getReviewsByHostHandle(handle, pageable));
    }
}
