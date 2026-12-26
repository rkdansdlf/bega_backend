package com.example.notification.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.notification.dto.NotificationCategorySummaryDto;
import com.example.notification.service.NotificationCategorySummaryService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

@ExtendWith(MockitoExtension.class)
class NotificationCategorySummaryControllerTest {

    @Mock
    private NotificationCategorySummaryService categorySummaryService;

    @InjectMocks
    private NotificationCategorySummaryController controller;

    @Test
    @DisplayName("내 알림 카테고리별 미읽음 요약 조회 결과를 200 OK로 반환한다")
    void getMyCategorySummary_returnsSummary() {
        NotificationCategorySummaryDto expected = new NotificationCategorySummaryDto(5, 2, 1, 1, 1);
        when(categorySummaryService.getCategorySummary(42L)).thenReturn(expected);

        ResponseEntity<NotificationCategorySummaryDto> result = controller.getMyCategorySummary(42L);

        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(result.getBody()).isEqualTo(expected);
        verify(categorySummaryService).getCategorySummary(42L);
    }
}
