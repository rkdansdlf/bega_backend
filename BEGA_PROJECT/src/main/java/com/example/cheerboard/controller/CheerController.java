package com.example.cheerboard.controller;

import com.example.cheerboard.dto.CreatePostReq;
import com.example.common.ratelimit.RateLimit;
import com.example.cheerboard.dto.UpdatePostReq;
import com.example.cheerboard.dto.PostSummaryRes;
import com.example.cheerboard.dto.PostDetailRes;
import com.example.cheerboard.dto.PostLightweightSummaryRes;
import com.example.cheerboard.dto.PostChangesResponse;
import com.example.cheerboard.dto.CreateCommentReq;
import com.example.cheerboard.dto.CommentRes;
import com.example.cheerboard.dto.LikeToggleResponse;
import com.example.cheerboard.dto.RepostToggleResponse;
import com.example.cheerboard.dto.QuoteRepostReq;
import com.example.cheerboard.dto.BookmarkResponse;
import com.example.cheerboard.dto.ReportCaseRes;
import com.example.cheerboard.dto.LinkedPostLookupRes;
import jakarta.validation.Valid;
import com.example.cheerboard.dto.ReportRequest;
import com.example.cheerboard.service.CheerService;
import com.example.cheerboard.service.CheerPostCreationResult;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.*;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.access.prepost.PreAuthorize;

@Tag(name = "응원 게시판", description = "게시물 CRUD, 좋아요, 댓글, 신고, 북마크, 리포스트")
@RestController
@RequestMapping("/api/cheer")
@RequiredArgsConstructor
public class CheerController {

    private final CheerService svc;
    private final com.example.cheerboard.service.CheerBattleService battleService;

    @GetMapping("/posts")
    public ResponseEntity<?> list(
            @RequestParam(required = false) String teamId,
            @RequestParam(required = false) String postType,
            @RequestParam(required = false, defaultValue = "false") boolean summary,
            @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
        if (summary) {
            // Return lightweight response with minimal data
            Page<PostLightweightSummaryRes> lightweightPage = svc.listLightweight(teamId, postType, pageable);
            return ResponseEntity.ok(lightweightPage);
        } else {
            // Return full response (backwards compatible)
            Page<PostSummaryRes> fullPage = svc.list(teamId, postType, pageable);
            return ResponseEntity.ok(fullPage);
        }
    }

    @GetMapping("/posts/hot")
    public Page<PostSummaryRes> listHot(
            @RequestParam(required = false, defaultValue = "HYBRID") String algorithm,
            @PageableDefault(size = 20) Pageable pageable) {
        return svc.getHotPosts(pageable, algorithm);
    }

    /**
     * 게시글 변경사항 체크 (폴링용 경량 엔드포인트)
     * - 특정 ID 이후의 새 게시글 수와 최신 ID만 반환
     * - 최소 페이로드로 효율적인 폴링 지원
     *
     * @param sinceId 마지막으로 확인한 게시글 ID
     * @param teamId  팀 필터 (선택사항)
     * @return 새 게시글 수와 최신 게시글 ID
     */
    @RateLimit(limit = 60, window = 60, key = "cheer:post_changes", failClosed = true)
    @GetMapping("/posts/changes")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "게시글 변경 정보",
                    content = @Content(schema = @Schema(implementation = PostChangesResponse.class))),
            @ApiResponse(responseCode = "429", description = "게시글 변경 폴링 요청 한도 초과",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class)))
    })
    public PostChangesResponse checkChanges(
            @RequestParam(required = false) Long sinceId,
            @RequestParam(required = false) String teamId) {
        return svc.checkPostChanges(sinceId, teamId);
    }

    /**
     * 팔로우한 유저들의 게시글 조회 (팔로우 피드)
     */
    @GetMapping("/posts/following")
    @PreAuthorize("isAuthenticated()")
    public Page<PostSummaryRes> listFollowing(
            @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
        return svc.listFollowingPosts(pageable);
    }

    @GetMapping("/me/posts")
    @PreAuthorize("isAuthenticated()")
    public Page<PostSummaryRes> listMyPosts(
            @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
        return svc.listMyPosts(pageable);
    }

    @PostMapping(value = "/posts/{id}/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("isAuthenticated()")
    @RateLimit(limit = 10, window = 60, key = "image:cheer")
    public ResponseEntity<java.util.List<com.example.cheerboard.storage.dto.PostImageDto>> uploadImages(
            @PathVariable Long id,
            @RequestPart("files") java.util.List<org.springframework.web.multipart.MultipartFile> images) {
        return ResponseEntity.status(HttpStatus.CREATED).body(svc.uploadImages(id, images));
    }

    @GetMapping("/posts/{id}/images")
    public java.util.List<com.example.cheerboard.storage.dto.PostImageDto> getImages(@PathVariable Long id) {
        return svc.getPostImages(id);
    }

    @GetMapping("/posts/search")
    public Page<PostSummaryRes> search(
            @RequestParam String q,
            @RequestParam(required = false) String teamId,
            @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
        return svc.search(q, teamId, pageable);
    }

    @GetMapping("/posts/{id}")
    public PostDetailRes get(@PathVariable Long id) {
        return svc.get(id);
    }

    @RateLimit(limit = 5, window = 60) // 1분에 최대 5개 게시글
    @PostMapping("/posts")
    @PreAuthorize("isAuthenticated()")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "기존 활성 연결 게시글 반환",
                    content = @Content(schema = @Schema(implementation = PostDetailRes.class))),
            @ApiResponse(responseCode = "201", description = "새 게시글 생성",
                    content = @Content(schema = @Schema(implementation = PostDetailRes.class))),
            @ApiResponse(responseCode = "400", description = "내용이 비어 있거나 길이 제한을 초과함",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class))),
            @ApiResponse(responseCode = "413", description = "요청 본문이 64KiB를 초과함",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class)))
    })
    public ResponseEntity<PostDetailRes> create(@Valid @RequestBody CreatePostReq req) {
        CheerPostCreationResult result = svc.createPost(req);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(result.post());
    }

    @GetMapping("/posts/linked")
    @PreAuthorize("isAuthenticated()")
    @RateLimit(limit = 30, window = 60, key = "cheer:linked")
    public LinkedPostLookupRes linked(
            @RequestParam(required = false) Long diaryId,
            @RequestParam(required = false) Long partyId) {
        return svc.lookupLinkedPost(diaryId, partyId);
    }

    @PutMapping("/posts/{id}")
    @PreAuthorize("isAuthenticated()")
    @RateLimit(limit = 5, window = 60, key = "cheer:post_update", failClosed = true)
    @ApiResponses({
            @ApiResponse(responseCode = "400", description = "내용이 비어 있거나 길이 제한을 초과함",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class))),
            @ApiResponse(responseCode = "429", description = "게시글 수정 요청 한도 초과",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class))),
            @ApiResponse(responseCode = "413", description = "요청 본문이 64KiB를 초과함",
                    content = @Content(schema = @Schema(implementation = com.example.common.dto.ApiResponse.class)))
    })
    public PostDetailRes update(@PathVariable Long id, @Valid @RequestBody UpdatePostReq req) {
        return svc.updatePost(id, req);
    }

    @DeleteMapping("/posts/{id}")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long id) {
        svc.deletePost(id);
    }

    @RateLimit(limit = 10, window = 60) // 1분에 최대 10번 좋아요 토글
    @PostMapping("/posts/{id}/like")
    @PreAuthorize("isAuthenticated()")
    public LikeToggleResponse toggleLike(@PathVariable Long id) {
        return svc.toggleLike(id);
    }

    @PostMapping("/posts/{id}/bookmark")
    @PreAuthorize("isAuthenticated()")
    public BookmarkResponse toggleBookmark(@PathVariable Long id) {
        return svc.toggleBookmark(id);
    }

    @RateLimit(limit = 10, window = 60) // 1분에 최대 10번 리포스트 토글
    @PostMapping("/posts/{id}/repost")
    @PreAuthorize("isAuthenticated()")
    public RepostToggleResponse toggleRepost(@PathVariable Long id) {
        return svc.toggleRepost(id);
    }

    /**
     * 리포스트 취소
     * - 작성한 리포스트 게시글 삭제
     * - 원본 게시글의 리포스트 수 감소
     * - 원본 게시글의 repostedByMe 상태 false로 변경
     */
    @RateLimit(limit = 10, window = 60) // 1분에 최대 10번 리포스트 취소
    @DeleteMapping("/posts/{id}/repost")
    @PreAuthorize("isAuthenticated()")
    public RepostToggleResponse cancelRepost(@PathVariable Long id) {
        return svc.cancelRepost(id);
    }

    /**
     * 인용 리포스트 생성
     * - 원글을 첨부하면서 의견(코멘트)을 덧붙여 작성
     * - 여러 번 가능 (토글 아님)
     */
    @RateLimit(limit = 5, window = 60) // 1분에 최대 5번 인용 리포스트
    @PostMapping("/posts/{id}/quote")
    @PreAuthorize("isAuthenticated()")
    public PostDetailRes createQuoteRepost(
            @PathVariable Long id,
            @Valid @RequestBody QuoteRepostReq req) {
        return svc.createQuoteRepost(id, req);
    }

    @GetMapping("/bookmarks")
    @PreAuthorize("isAuthenticated()")
    public Page<PostSummaryRes> getBookmarks(
            @PageableDefault(size = 20) Pageable pageable) {
        return svc.getBookmarkedPosts(pageable);
    }

    @RateLimit(limit = 3, window = 60) // 1분에 최대 3번 신고
    @PostMapping("/posts/{id}/report")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<ReportCaseRes> reportPost(
            @PathVariable Long id,
            @Valid @RequestBody ReportRequest req) {
        return ResponseEntity.ok(svc.reportPost(id, req));
    }

    @GetMapping("/posts/{id}/comments")
    public Page<CommentRes> comments(@PathVariable Long id,
            @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
        return svc.listComments(id, pageable);
    }

    @RateLimit(limit = 10, window = 60) // 1분에 최대 10개 댓글
    @PostMapping("/posts/{id}/comments")
    @PreAuthorize("isAuthenticated()")
    public CommentRes addComment(@PathVariable Long id, @Valid @RequestBody CreateCommentReq req) {
        return svc.addComment(id, req);
    }

    @DeleteMapping("/comments/{commentId}")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteComment(@PathVariable Long commentId) {
        svc.deleteComment(commentId);
    }

    @RateLimit(limit = 10, window = 60) // 1분에 최대 10번 댓글 좋아요 토글
    @PostMapping("/comments/{commentId}/like")
    @PreAuthorize("isAuthenticated()")
    public LikeToggleResponse toggleCommentLike(@PathVariable Long commentId) {
        return svc.toggleCommentLike(commentId);
    }

    @RateLimit(limit = 10, window = 60) // 1분에 최대 10개 답글
    @PostMapping("/posts/{postId}/comments/{parentCommentId}/replies")
    @PreAuthorize("isAuthenticated()")
    public CommentRes addReply(@PathVariable Long postId, @PathVariable Long parentCommentId,
            @Valid @RequestBody CreateCommentReq req) {
        return svc.addReply(postId, parentCommentId, req);
    }

    @GetMapping("/user/{handle}/posts")
    public Page<PostSummaryRes> listByUser(@PathVariable String handle,
            @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
        return svc.listByUserHandle(handle, pageable);
    }

    @GetMapping("/battle/{gameId}/status")
    public com.example.cheerboard.dto.CheerBattleStatusRes getBattleStatus(
            @PathVariable String gameId,
            java.security.Principal principal) {

        java.util.Map<String, Integer> stats = battleService.getGameStats(gameId);
        String myVote = null;
        if (principal != null) {
            try {
                Long userId = Long.valueOf(principal.getName());
                myVote = battleService.getUserVote(gameId, userId);
            } catch (NumberFormatException e) {
                // Ignore invalid principal formats silently for status endpoint
            }
        }

        return com.example.cheerboard.dto.CheerBattleStatusRes.builder()
                .stats(stats)
                .myVote(myVote)
                .build();
    }
}
