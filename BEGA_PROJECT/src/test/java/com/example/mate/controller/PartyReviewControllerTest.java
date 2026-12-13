package com.example.mate.controller;

import com.example.common.exception.AuthenticationRequiredException;
import com.example.mate.dto.PartyReviewDTO;
import com.example.mate.service.PartyReviewService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PartyReviewControllerTest {

    @Mock
    private PartyReviewService partyReviewService;

    @InjectMocks
    private PartyReviewController controller;

    @Test
    @DisplayName("리뷰 작성 시 201을 반환한다")
    void createReview_returns201() {
        PartyReviewDTO.Request req = PartyReviewDTO.Request.builder().partyId(5L).rating(5).build();
        PartyReviewDTO.Response resp = PartyReviewDTO.Response.builder().id(1L).build();
        when(partyReviewService.createReview(req, 42L)).thenReturn(resp);

        ResponseEntity<?> result = controller.createReview(req, 42L);

        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(result.getBody()).isEqualTo(resp);
    }

    @Test
    @DisplayName("파티별 리뷰 목록을 조회한다")
    void getReviewsByParty_returnsList() {
        PartyReviewDTO.Response resp = PartyReviewDTO.Response.builder().id(1L).build();
        when(partyReviewService.getReviewsByParty(5L, 42L)).thenReturn(List.of(resp));

        ResponseEntity<List<PartyReviewDTO.Response>> result = controller.getReviewsByParty(5L, 42L);

        assertThat(result.getBody()).hasSize(1);
        verify(partyReviewService).getReviewsByParty(5L, 42L);
    }

    @Test
    @DisplayName("파티별 리뷰 목록 조회는 인증 사용자를 요구한다")
    void getReviewsByParty_requiresAuthenticatedUser() {
        assertThatThrownBy(() -> controller.getReviewsByParty(5L, null))
                .isInstanceOf(AuthenticationRequiredException.class);
    }

    @Test
    @DisplayName("호스트 후기 조회는 최신순으로 페이지를 반환한다 (공개)")
    void getReviewsByHost_returnsPage() {
        PartyReviewDTO.Response resp = PartyReviewDTO.Response.builder().id(1L).build();
        Pageable pageable = PageRequest.of(1, 30, Sort.by(Sort.Direction.DESC, "createdAt")
                .and(Sort.by(Sort.Direction.DESC, "id")));
        Page<PartyReviewDTO.Response> page = new PageImpl<>(List.of(resp), pageable, 31);
        when(partyReviewService.getReviewsByHostHandle("nick", pageable)).thenReturn(page);

        ResponseEntity<Page<PartyReviewDTO.Response>> result = controller.getReviewsByHost("nick", 1, 30);

        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(result.getBody()).isEqualTo(page);
        verify(partyReviewService).getReviewsByHostHandle("nick", pageable);
    }

    @Test
    @DisplayName("호스트 후기 페이지 범위를 벗어나면 서비스 조회 전에 거부한다")
    void getReviewsByHost_rejectsInvalidPageBoundsBeforeServiceCall() {
        assertThatThrownBy(() -> controller.getReviewsByHost("nick", -1, 30))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.getReviewsByHost("nick", 101, 30))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.getReviewsByHost("nick", 0, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.getReviewsByHost("nick", 0, 101))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(partyReviewService);
    }
}
