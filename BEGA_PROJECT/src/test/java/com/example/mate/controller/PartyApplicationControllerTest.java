package com.example.mate.controller;

import com.example.mate.dto.PartyApplicationDTO;
import com.example.mate.service.PartyApplicationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PartyApplicationControllerTest {

    @Mock
    private PartyApplicationService applicationService;

    @InjectMocks
    private PartyApplicationController controller;

    // ── createApplication ──

    @Test
    @DisplayName("신청 생성 시 201 상태코드를 반환한다")
    void createApplication_returns201() {
        PartyApplicationDTO.Request request = PartyApplicationDTO.Request.builder().partyId(1L).build();
        PartyApplicationDTO.Response response = PartyApplicationDTO.Response.builder().id(10L).partyId(1L).build();
        when(applicationService.createApplication(request, 42L)).thenReturn(response);

        ResponseEntity<?> result = controller.createApplication(request, 42L);

        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(result.getBody()).isEqualTo(response);
    }

    // ── getApplicationsByPartyId ──

    @Test
    @DisplayName("파티별 신청 목록을 조회한다")
    void getApplicationsByPartyId_returnsPage() {
        PartyApplicationDTO.Response resp = PartyApplicationDTO.Response.builder().id(1L).build();
        PartyApplicationDTO.PageResponse page = page(List.of(resp), 1, 30, 61, 3, false);
        when(applicationService.getApplicationsByPartyId(eq(5L), eq(42L), any(Pageable.class))).thenReturn(page);

        ResponseEntity<?> result = controller.getApplicationsByPartyId(5L, 42L, 1, 30);

        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(result.getBody()).isEqualTo(page);
        verify(applicationService).getApplicationsByPartyId(eq(5L), eq(42L), eq(pageRequest(1, 30)));
    }

    // ── getMyApplicationByPartyId ──

    @Test
    @DisplayName("특정 파티에 대한 내 신청을 조회한다")
    void getMyApplicationByPartyId_returnsResponse() {
        PartyApplicationDTO.Response resp = PartyApplicationDTO.Response.builder().id(1L).partyId(5L).build();
        when(applicationService.getMyApplicationByPartyId(5L, 42L)).thenReturn(resp);

        ResponseEntity<?> result = controller.getMyApplicationByPartyId(5L, 42L);

        assertThat(result.getBody()).isEqualTo(resp);
    }

    // ── getMyApplications ──

    @Test
    @DisplayName("내 전체 신청 목록을 조회한다")
    void getMyApplications_returnsPage() {
        PartyApplicationDTO.PageResponse page = page(List.of(), 0, 30, 0, 0, true);
        when(applicationService.getMyApplications(eq(42L), any(Pageable.class))).thenReturn(page);

        ResponseEntity<?> result = controller.getMyApplications(42L, 0, 30);

        assertThat(result.getBody()).isEqualTo(page);
        verify(applicationService).getMyApplications(eq(42L), eq(pageRequest(0, 30)));
    }

    // ── getPendingApplications ──

    @Test
    @DisplayName("대기 중인 신청 목록을 조회한다")
    void getPendingApplications_returnsPage() {
        PartyApplicationDTO.Response resp = PartyApplicationDTO.Response.builder().id(1L).build();
        PartyApplicationDTO.PageResponse page = page(List.of(resp), 0, 30, 1, 1, true);
        when(applicationService.getPendingApplications(eq(5L), eq(42L), any(Pageable.class))).thenReturn(page);

        ResponseEntity<?> result = controller.getPendingApplications(5L, 42L, 0, 30);

        assertThat(result.getBody()).isEqualTo(page);
    }

    // ── getApprovedApplications ──

    @Test
    @DisplayName("승인된 신청 목록을 조회한다")
    void getApprovedApplications_returnsPage() {
        PartyApplicationDTO.PageResponse page = page(List.of(), 0, 30, 0, 0, true);
        when(applicationService.getApprovedApplications(eq(5L), eq(42L), any(Pageable.class))).thenReturn(page);

        ResponseEntity<?> result = controller.getApprovedApplications(5L, 42L, 0, 30);

        assertThat(result.getBody()).isEqualTo(page);
    }

    // ── getRejectedApplications ──

    @Test
    @DisplayName("거절된 신청 목록을 조회한다")
    void getRejectedApplications_returnsPage() {
        PartyApplicationDTO.PageResponse page = page(List.of(), 0, 30, 0, 0, true);
        when(applicationService.getRejectedApplications(eq(5L), eq(42L), any(Pageable.class))).thenReturn(page);

        ResponseEntity<?> result = controller.getRejectedApplications(5L, 42L, 0, 30);

        assertThat(result.getBody()).isEqualTo(page);
    }

    @Test
    @DisplayName("신청 목록의 page와 size가 허용 범위를 벗어나면 서비스 조회 전에 거부한다")
    void applicationPage_rejectsInvalidBoundsBeforeQuery() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.getMyApplications(42L, -1, 30))
                .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.getApplicationsByPartyId(5L, 42L, 0, 101))
                .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.getPendingApplications(5L, 42L, 0, 0))
                .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.getApprovedApplications(5L, 42L, -1, 30))
                .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.getRejectedApplications(5L, 42L, 0, 101))
                .isInstanceOf(com.example.common.exception.BadRequestBusinessException.class);

        org.mockito.Mockito.verifyNoInteractions(applicationService);
    }

    @Test
    @DisplayName("신청 목록은 최대 페이지 크기 100을 허용한다")
    void applicationPage_allowsMaximumSize() {
        PartyApplicationDTO.PageResponse page = page(List.of(), 0, 100, 0, 0, true);
        when(applicationService.getMyApplications(eq(42L), any(Pageable.class))).thenReturn(page);

        ResponseEntity<?> result = controller.getMyApplications(42L, 0, 100);

        assertThat(result.getBody()).isEqualTo(page);
        verify(applicationService).getMyApplications(eq(42L), eq(pageRequest(0, 100)));
    }

    // ── approveApplication ──

    @Test
    @DisplayName("신청을 승인한다")
    void approveApplication_returnsResponse() {
        PartyApplicationDTO.Response resp = PartyApplicationDTO.Response.builder().id(10L).build();
        when(applicationService.approveApplication(10L, 42L)).thenReturn(resp);

        ResponseEntity<?> result = controller.approveApplication(10L, 42L);

        assertThat(result.getBody()).isEqualTo(resp);
        verify(applicationService).approveApplication(10L, 42L);
    }

    // ── rejectApplication ──

    @Test
    @DisplayName("신청을 거절한다")
    void rejectApplication_returnsResponse() {
        PartyApplicationDTO.Response resp = PartyApplicationDTO.Response.builder().id(10L).build();
        when(applicationService.rejectApplication(10L, 42L)).thenReturn(resp);

        ResponseEntity<?> result = controller.rejectApplication(10L, 42L);

        assertThat(result.getBody()).isEqualTo(resp);
        verify(applicationService).rejectApplication(10L, 42L);
    }

    // ── cancelApplicationWithReason ──

    @Test
    @DisplayName("취소 사유가 있으면 요청 본문을 서비스에 전달한다")
    void cancelApplicationWithReason_withBody_passesRequest() {
        PartyApplicationDTO.CancelRequest cancelReq = PartyApplicationDTO.CancelRequest.builder()
                .cancelMemo("변심").build();
        PartyApplicationDTO.CancelResponse cancelResp = PartyApplicationDTO.CancelResponse.builder()
                .applicationId(10L).build();
        when(applicationService.cancelApplication(eq(10L), eq(42L), eq(cancelReq))).thenReturn(cancelResp);

        ResponseEntity<?> result = controller.cancelApplicationWithReason(10L, cancelReq, 42L);

        assertThat(result.getBody()).isEqualTo(cancelResp);
    }

    @Test
    @DisplayName("취소 사유가 없으면 빈 CancelRequest를 생성해 전달한다")
    void cancelApplicationWithReason_withoutBody_usesEmptyRequest() {
        PartyApplicationDTO.CancelResponse cancelResp = PartyApplicationDTO.CancelResponse.builder()
                .applicationId(10L).build();
        when(applicationService.cancelApplication(eq(10L), eq(42L), any(PartyApplicationDTO.CancelRequest.class)))
                .thenReturn(cancelResp);

        ResponseEntity<?> result = controller.cancelApplicationWithReason(10L, null, 42L);

        assertThat(result.getBody()).isEqualTo(cancelResp);
    }

    // ── cancelApplication (DELETE) ──

    @Test
    @DisplayName("신청 삭제 시 204를 반환한다")
    void cancelApplication_delete_returns204() {
        ResponseEntity<?> result = controller.cancelApplication(10L, 42L);

        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(applicationService).cancelApplication(10L, 42L);
    }

    private static PartyApplicationDTO.PageResponse page(
            List<PartyApplicationDTO.Response> content,
            int number,
            int size,
            long totalElements,
            int totalPages,
            boolean last) {
        return PartyApplicationDTO.PageResponse.builder()
                .content(content)
                .number(number)
                .size(size)
                .totalElements(totalElements)
                .totalPages(totalPages)
                .last(last)
                .build();
    }

    private static Pageable pageRequest(int page, int size) {
        return PageRequest.of(page, size, Sort.by(Sort.Order.desc("id")));
    }
}
