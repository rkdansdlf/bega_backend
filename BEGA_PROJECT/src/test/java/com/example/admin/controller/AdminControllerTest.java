package com.example.admin.controller;

import com.example.admin.dto.*;
import com.example.admin.service.AdminService;
import com.example.auth.service.AccountDeletionFinalizationService;
import com.example.BegaDiary.Service.SeatViewService;
import com.example.common.dto.ApiResponse;
import com.example.common.exception.GlobalExceptionHandler;
import com.example.prediction.GameInningScoreRequestDto;
import com.example.prediction.GameStatusMismatchDto;
import com.example.prediction.GameScoreSyncBatchResultDto;
import com.example.prediction.GameScoreSyncResultDto;
import com.example.prediction.GameStatusMismatchBatchResultDto;
import com.example.prediction.GameStatusRepairBatchResultDto;
import com.example.prediction.NonCanonicalGameDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.validation.beanvalidation.MethodValidationInterceptor;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class AdminControllerTest {

    @Mock
    private AdminService adminService;

    @Mock
    private SeatViewService seatViewService;

    @InjectMocks
    private AdminController controller;

    @Test
    @DisplayName("이의제기 사유 1200자는 허용한다")
    void requestAppeal_acceptsMaximumLengthReason() throws Exception {
        AdminReportDto dto = AdminReportDto.builder().id(1L).build();
        when(adminService.requestAppeal(eq(1L), any(AdminReportAppealReq.class), isNull())).thenReturn(dto);

        validatorMockMvc().perform(post("/api/admin/reports/1/appeal")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"appealReason\":\"" + "r".repeat(1200) + "\"}"))
                .andExpect(status().isOk());

        verify(adminService).requestAppeal(eq(1L), argThat(req -> req.appealReason().length() == 1200), isNull());
    }

    @Test
    @DisplayName("이의제기 사유 1201자는 저장 전에 validation error로 거부한다")
    void requestAppeal_rejectsOverlongReasonBeforeServiceCall() throws Exception {
        validatorMockMvc().perform(post("/api/admin/reports/1/appeal")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"appealReason\":\"" + "r".repeat(1201) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors.appealReason").value("이의제기 사유는 1200자 이하여야 합니다."));

        verifyNoInteractions(adminService);
    }

    @Test
    @DisplayName("이의제기 결정 PATCH는 관리자 전용 계약을 유지한다")
    void decideAppeal_isAdminOnlyAndAcceptsSupportedDecision() throws Exception {
        AdminReportDto dto = AdminReportDto.builder().id(1L).appealStatus("REVIEWING").build();
        when(adminService.decideReportAppeal(eq(1L), any(AdminReportAppealDecisionReq.class), isNull()))
                .thenReturn(dto);

        validatorMockMvc().perform(patch("/api/admin/reports/1/appeal")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"REVIEWING\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.appealStatus").value("REVIEWING"));

        verify(adminService).decideReportAppeal(eq(1L),
                argThat(req -> req.decision() == AdminReportAppealDecision.REVIEWING), isNull());
        assertThat(AdminController.class.getAnnotation(PreAuthorize.class).value())
                .isEqualTo("hasRole('ADMIN')");
    }

    @Test
    @DisplayName("이의제기 결정이 null이면 service 호출 전에 거부한다")
    void decideAppeal_rejectsNullDecision() throws Exception {
        validatorMockMvc().perform(patch("/api/admin/reports/1/appeal")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        verifyNoInteractions(adminService);
    }

    private MockMvc validatorMockMvc() {
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setValidator(validator)
                .build();
    }

    private MockMvc methodValidationMockMvc() {
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        ProxyFactory proxyFactory = new ProxyFactory(controller);
        proxyFactory.addAdvice(
                new MethodValidationInterceptor((jakarta.validation.Validator) validator));
        return MockMvcBuilders.standaloneSetup(proxyFactory.getProxy())
                .setControllerAdvice(new GlobalExceptionHandler())
                .setValidator(validator)
                .build();
    }

    // ── getStats ──

    @Test
    @DisplayName("대시보드 통계를 조회한다")
    void getStats_returnsSuccess() {
        AdminStatsDto stats = mock(AdminStatsDto.class);
        when(adminService.getStats()).thenReturn(stats);

        ResponseEntity<ApiResponse<AdminStatsDto>> result = controller.getStats();

        assertThat(result.getBody().isSuccess()).isTrue();
        assertThat(result.getBody().getData()).isEqualTo(stats);
    }

    // ── getUsers ──

    @Test
    @DisplayName("검색어가 있으면 검색어로 유저 목록을 조회한다")
    void getUsers_withSearch_callsServiceWithSearch() {
        List<AdminUserDto> users = List.of(mock(AdminUserDto.class));
        when(adminService.getUsers("test")).thenReturn(users);

        ResponseEntity<ApiResponse<List<AdminUserDto>>> result = controller.getUsers("test");

        assertThat(result.getBody().isSuccess()).isTrue();
        verify(adminService).getUsers("test");
    }

    @Test
    @DisplayName("검색어가 없으면 null로 조회한다")
    void getUsers_withoutSearch_callsServiceWithNull() {
        when(adminService.getUsers(null)).thenReturn(List.of());

        controller.getUsers(null);

        verify(adminService).getUsers(null);
    }

    // ── getPosts ──

    @Test
    @DisplayName("게시글 목록을 조회한다")
    void getPosts_returnsSuccess() {
        when(adminService.getPosts()).thenReturn(List.of());

        ResponseEntity<ApiResponse<List<AdminPostDto>>> result = controller.getPosts();

        assertThat(result.getBody().isSuccess()).isTrue();
    }

    // ── getReports ──

    @Test
    @DisplayName("필터로 신고 목록을 조회한다")
    void getReports_withFilters_callsServiceCorrectly() {
        Page<AdminReportDto> page = new PageImpl<>(List.of());
        when(adminService.getReports("PENDING", "SPAM", LocalDate.of(2026, 1, 1), LocalDate.of(2026, 3, 1), 0, 20))
                .thenReturn(page);

        ResponseEntity<ApiResponse<Page<AdminReportDto>>> result = controller.getReports("PENDING", "SPAM",
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 3, 1), 0, 20);

        assertThat(result.getBody().isSuccess()).isTrue();
    }

    @Test
    void getReports_rejectsPageSizeAbove100BeforeServiceCall() throws Exception {
        methodValidationMockMvc().perform(get("/api/admin/reports").param("size", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        verifyNoInteractions(adminService);
    }

    // ── getReport ──

    @Test
    @DisplayName("신고 상세를 조회한다")
    void getReport_returnsSuccess() {
        AdminReportDto dto = mock(AdminReportDto.class);
        when(adminService.getReport(1L)).thenReturn(dto);

        ResponseEntity<ApiResponse<AdminReportDto>> result = controller.getReport(1L);

        assertThat(result.getBody().getData()).isEqualTo(dto);
    }

    // ── getSeatViews ──

    @Test
    @DisplayName("시야뷰 후보 목록을 필터로 조회한다")
    void getSeatViews_withFilters_callsServiceCorrectly() {
        when(seatViewService.getAdminSeatViews("PENDING", "JAMSIL", "good", null, true, 2, 40))
                .thenReturn(Page.empty());

        controller.getSeatViews("PENDING", "JAMSIL", "good", null, true, 2, 40);

        verify(seatViewService).getAdminSeatViews("PENDING", "JAMSIL", "good", null, true, 2, 40);
    }

    // ── getSeatView ──

    @Test
    @DisplayName("시야뷰 후보 상세를 조회한다")
    void getSeatView_returnsSuccess() {
        AdminSeatViewDto dto = mock(AdminSeatViewDto.class);
        when(seatViewService.getAdminSeatView(1L)).thenReturn(dto);

        ResponseEntity<ApiResponse<AdminSeatViewDto>> result = controller.getSeatView(1L);

        assertThat(result.getBody().getData()).isEqualTo(dto);
    }

    // ── handleSeatView ──

    @Test
    @DisplayName("시야뷰를 처리한다")
    void handleSeatView_returnsSuccess() {
        AdminSeatViewActionReq req = mock(AdminSeatViewActionReq.class);
        AdminSeatViewDto dto = mock(AdminSeatViewDto.class);
        when(seatViewService.reviewSeatView(1L, 42L, req)).thenReturn(dto);

        ResponseEntity<ApiResponse<AdminSeatViewDto>> result = controller.handleSeatView(42L, 1L, req);

        assertThat(result.getBody().getData()).isEqualTo(dto);
    }

    @Test
    void handleSeatView_acceptsMaximumLengthKoreanAdminMemo() throws Exception {
        String memo = "검".repeat(1000);
        AdminSeatViewDto dto = mock(AdminSeatViewDto.class);
        when(seatViewService.reviewSeatView(eq(1L), isNull(), any(AdminSeatViewActionReq.class))).thenReturn(dto);

        validatorMockMvc().perform(patch("/api/admin/seat-views/1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adminLabel\":\"SEAT_VIEW\",\"moderationStatus\":\"APPROVED\",\"adminMemo\":\"" + memo + "\"}"))
                .andExpect(status().isOk());

        verify(seatViewService).reviewSeatView(eq(1L), isNull(), argThat(req -> memo.equals(req.adminMemo())));
    }

    @Test
    void handleSeatView_rejectsOverlongAdminMemoBeforeServiceCall() throws Exception {
        validatorMockMvc().perform(patch("/api/admin/seat-views/1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"adminLabel\":\"SEAT_VIEW\",\"moderationStatus\":\"APPROVED\",\"adminMemo\":\""
                                + "검".repeat(1001) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors.adminMemo").value("시야뷰 검수 메모는 1000자 이하여야 합니다."));

        verifyNoInteractions(seatViewService);
    }

    // ── handleReport ──

    @Test
    @DisplayName("신고를 처리한다")
    void handleReport_returnsSuccess() {
        AdminReportActionReq req = mock(AdminReportActionReq.class);
        AdminReportDto dto = mock(AdminReportDto.class);
        when(adminService.handleReport(1L, req, 42L)).thenReturn(dto);

        ResponseEntity<ApiResponse<AdminReportDto>> result = controller.handleReport(42L, 1L, req);

        assertThat(result.getBody().getData()).isEqualTo(dto);
    }

    @Test
    @DisplayName("신고 조치 메모 1000자는 허용한다")
    void handleReport_acceptsMaximumLengthAdminMemo() throws Exception {
        String memo = "검".repeat(1000);
        AdminReportDto dto = AdminReportDto.builder().id(1L).build();
        when(adminService.handleReport(eq(1L), any(AdminReportActionReq.class), isNull())).thenReturn(dto);

        validatorMockMvc().perform(patch("/api/admin/reports/1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"TAKE_DOWN\",\"adminMemo\":\"" + memo + "\"}"))
                .andExpect(status().isOk());

        verify(adminService).handleReport(eq(1L), argThat(req -> memo.equals(req.adminMemo())), isNull());
    }

    @Test
    @DisplayName("신고 조치 메모 1001자는 service 호출 전에 거부한다")
    void handleReport_rejectsOverlongAdminMemoBeforeServiceCall() throws Exception {
        validatorMockMvc().perform(patch("/api/admin/reports/1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"TAKE_DOWN\",\"adminMemo\":\"" + "검".repeat(1001) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors.adminMemo").value("관리자 메모는 1000자 이하여야 합니다."));

        verifyNoInteractions(adminService);
    }

    // ── requestAppeal ──

    @Test
    @DisplayName("이의제기를 등록한다")
    void requestAppeal_returnsSuccess() {
        AdminReportAppealReq req = mock(AdminReportAppealReq.class);
        AdminReportDto dto = mock(AdminReportDto.class);
        when(adminService.requestAppeal(1L, req, 42L)).thenReturn(dto);

        ResponseEntity<ApiResponse<AdminReportDto>> result = controller.requestAppeal(42L, 1L, req);

        assertThat(result.getBody().getData()).isEqualTo(dto);
    }

    // ── getMates ──

    @Test
    @DisplayName("메이트 목록을 조회한다")
    void getMates_returnsSuccess() {
        when(adminService.getMates()).thenReturn(List.of());

        ResponseEntity<ApiResponse<List<AdminMateDto>>> result = controller.getMates();

        assertThat(result.getBody().isSuccess()).isTrue();
    }

    // ── deleteUser ──

    @Test
    @DisplayName("유저를 삭제한다")
    void deleteUser_returnsSuccess() {
        controller.deleteUser(42L, 1L);

        verify(adminService).deleteUser(1L, 42L);
    }

    @Test
    @DisplayName("purge 대기로 삭제가 보류되면 202를 응답한다")
    void deleteUser_returnsAcceptedWhenDeletionIsDeferred() {
        when(adminService.deleteUser(1L, 42L)).thenReturn(AccountDeletionFinalizationService.Outcome.DEFERRED);

        ResponseEntity<ApiResponse<Void>> result = controller.deleteUser(42L, 1L);

        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
    }

    @Test
    void deleteUser_rejectsMissingAuthenticatedActorId() {
        assertThatThrownBy(() -> controller.deleteUser(null, 42L))
                .isInstanceOf(AccessDeniedException.class);

        verify(adminService, never()).deleteUser(42L, null);
    }

    // ── deletePost ──

    @Test
    @DisplayName("게시글을 삭제한다")
    void deletePost_returnsSuccess() {
        ResponseEntity<ApiResponse<Void>> response = controller.deletePost(42L, 1L);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(adminService).deletePost(1L, 42L);
    }

    // ── deleteMate ──

    @Test
    @DisplayName("메이트를 삭제한다")
    void deleteMate_returnsSuccess() {
        controller.deleteMate(42L, 1L);

        verify(adminService).deleteMate(1L, 42L);
    }

    // ── getCacheStats ──

    @Test
    @DisplayName("캐시 통계를 조회한다")
    void getCacheStats_returnsSuccess() {
        Map<String, Object> stats = Map.of("hitRate", 0.95);
        when(adminService.getCacheStats()).thenReturn(stats);

        ResponseEntity<ApiResponse<Map<String, Object>>> result = controller.getCacheStats();

        assertThat(result.getBody().getData()).isEqualTo(stats);
    }

    // ── upsertInningScores ──

    @Test
    @DisplayName("이닝 스코어를 저장한다")
    void upsertInningScores_returnsSuccess() {
        List<GameInningScoreRequestDto> scores = List.of(mock(GameInningScoreRequestDto.class));
        when(adminService.upsertInningScores("GAME001", scores)).thenReturn(9);

        ResponseEntity<ApiResponse<Map<String, Object>>> result = controller.upsertInningScores("GAME001", scores);

        assertThat(result.getBody().isSuccess()).isTrue();
        Map<String, Object> data = result.getBody().getData();
        assertThat(data).containsEntry("gameId", "GAME001");
        assertThat(data).containsEntry("saved", 9);
    }

    @Test
    @DisplayName("경기 스냅샷을 동기화한다")
    void syncGameSnapshot_returnsSuccess() {
        GameScoreSyncResultDto resultDto = new GameScoreSyncResultDto(
                "GAME001",
                4,
                2,
                "COMPLETED",
                8,
                true,
                true,
                "LG",
                4
        );
        when(adminService.syncGameSnapshot("GAME001")).thenReturn(resultDto);

        ResponseEntity<ApiResponse<GameScoreSyncResultDto>> result = controller.syncGameSnapshot("GAME001");

        assertThat(result.getBody().isSuccess()).isTrue();
        assertThat(result.getBody().getData()).isEqualTo(resultDto);
    }

    @Test
    @DisplayName("날짜 범위 기준으로 경기 스냅샷을 일괄 동기화한다")
    void syncGameSnapshotsByDateRange_returnsSuccess() {
        GameScoreSyncBatchResultDto resultDto = new GameScoreSyncBatchResultDto(
                LocalDate.of(2026, 3, 29),
                LocalDate.of(2026, 3, 29),
                2,
                2,
                0,
                List.of()
        );
        when(adminService.syncGameSnapshotsByDateRange(LocalDate.of(2026, 3, 29), LocalDate.of(2026, 3, 29)))
                .thenReturn(resultDto);

        ResponseEntity<ApiResponse<GameScoreSyncBatchResultDto>> result = controller.syncGameSnapshotsByDateRange(
                LocalDate.of(2026, 3, 29),
                null
        );

        assertThat(result.getBody().isSuccess()).isTrue();
        assertThat(result.getBody().getData()).isEqualTo(resultDto);
    }

    @Test
    @DisplayName("날짜 범위 기준으로 경기 상태 불일치를 조회한다")
    void getGameStatusMismatches_returnsSuccess() {
        GameStatusMismatchBatchResultDto resultDto = new GameStatusMismatchBatchResultDto(
                LocalDate.of(2026, 3, 29),
                LocalDate.of(2026, 3, 29),
                5,
                2,
                List.<GameStatusMismatchDto>of(),
                1,
                List.<NonCanonicalGameDto>of()
        );
        when(adminService.findGameStatusMismatchesByDateRange(LocalDate.of(2026, 3, 29), LocalDate.of(2026, 3, 29)))
                .thenReturn(resultDto);

        ResponseEntity<ApiResponse<GameStatusMismatchBatchResultDto>> result = controller.getGameStatusMismatches(
                LocalDate.of(2026, 3, 29),
                null
        );

        assertThat(result.getBody().isSuccess()).isTrue();
        assertThat(result.getBody().getData()).isEqualTo(resultDto);
    }

    @Test
    @DisplayName("날짜 범위 기준으로 경기 상태 불일치를 dry-run 복구한다")
    void repairGameStatusMismatches_returnsSuccess() {
        GameStatusRepairBatchResultDto resultDto = new GameStatusRepairBatchResultDto(
                LocalDate.of(2026, 3, 29),
                LocalDate.of(2026, 3, 29),
                true,
                5,
                2,
                0,
                List.<GameStatusMismatchDto>of(),
                List.<GameScoreSyncResultDto>of(),
                1,
                List.<NonCanonicalGameDto>of()
        );
        when(adminService.repairGameStatusMismatchesByDateRange(LocalDate.of(2026, 3, 29), LocalDate.of(2026, 3, 29), true))
                .thenReturn(resultDto);

        ResponseEntity<ApiResponse<GameStatusRepairBatchResultDto>> result = controller.repairGameStatusMismatches(
                LocalDate.of(2026, 3, 29),
                null,
                true
        );

        assertThat(result.getBody().isSuccess()).isTrue();
        assertThat(result.getBody().getData()).isEqualTo(resultDto);
    }

    @Test
    @DisplayName("비정상 팀 코드 정제 tracker 목록을 조회한다")
    void getNonCanonicalCleanupTrackers_returnsSuccess() {
        List<AdminNonCanonicalCleanupTrackerDto> resultDto = List.of(
                new AdminNonCanonicalCleanupTrackerDto(
                        LocalDate.of(2026, 4, 14),
                        LocalDate.of(2026, 4, 14),
                        "https://tickets.example.com/noncanonical-20260414",
                        "ops-team",
                        "requested",
                        "raw team code cleanup requested",
                        java.time.LocalDateTime.of(2026, 4, 15, 10, 0),
                        List.of("20260414롯데00LG0")
                )
        );
        when(adminService.getNonCanonicalCleanupTrackers()).thenReturn(resultDto);

        ResponseEntity<ApiResponse<List<AdminNonCanonicalCleanupTrackerDto>>> result =
                controller.getNonCanonicalCleanupTrackers();

        assertThat(result.getBody().isSuccess()).isTrue();
        assertThat(result.getBody().getData()).isEqualTo(resultDto);
    }

    @Test
    @DisplayName("비정상 팀 코드 정제 tracker를 저장한다")
    void upsertNonCanonicalCleanupTracker_returnsSuccess() {
        AdminNonCanonicalCleanupTrackerUpsertRequest request = new AdminNonCanonicalCleanupTrackerUpsertRequest(
                "https://tickets.example.com/noncanonical-20260414",
                "ops-team",
                "requested",
                "raw team code cleanup requested",
                List.of("20260414롯데00LG0")
        );
        AdminNonCanonicalCleanupTrackerDto resultDto = new AdminNonCanonicalCleanupTrackerDto(
                LocalDate.of(2026, 4, 14),
                LocalDate.of(2026, 4, 14),
                "https://tickets.example.com/noncanonical-20260414",
                "ops-team",
                "requested",
                "raw team code cleanup requested",
                java.time.LocalDateTime.of(2026, 4, 15, 10, 0),
                List.of("20260414롯데00LG0")
        );
        when(adminService.upsertNonCanonicalCleanupTracker(
                LocalDate.of(2026, 4, 14),
                LocalDate.of(2026, 4, 14),
                request,
                42L
        )).thenReturn(resultDto);

        ResponseEntity<ApiResponse<AdminNonCanonicalCleanupTrackerDto>> result = controller.upsertNonCanonicalCleanupTracker(
                42L,
                LocalDate.of(2026, 4, 14),
                LocalDate.of(2026, 4, 14),
                request
        );

        assertThat(result.getBody().isSuccess()).isTrue();
        assertThat(result.getBody().getData()).isEqualTo(resultDto);
    }

    @Test
    @DisplayName("비정상 팀 코드 정제 tracker를 삭제한다")
    void deleteNonCanonicalCleanupTracker_returnsNoContent() {
        ResponseEntity<Void> result = controller.deleteNonCanonicalCleanupTracker(
                LocalDate.of(2026, 4, 14),
                LocalDate.of(2026, 4, 14)
        );

        assertThat(result.getStatusCode().value()).isEqualTo(204);
        verify(adminService).deleteNonCanonicalCleanupTracker(
                LocalDate.of(2026, 4, 14),
                LocalDate.of(2026, 4, 14)
        );
    }
}
