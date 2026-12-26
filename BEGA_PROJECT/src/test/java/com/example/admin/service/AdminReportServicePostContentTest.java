package com.example.admin.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.example.admin.dto.AdminReportDto;
import com.example.cheerboard.repo.AdminReportListProjection;
import com.example.cheerboard.repo.CheerReportRepo;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;

@ExtendWith(MockitoExtension.class)
class AdminReportServicePostContentTest {

    private static final String LONG_CONTENT = "가".repeat(300);

    @Mock
    private CheerReportRepo cheerReportRepo;
    @Mock
    private AdminReportListProjection projection;
    @InjectMocks
    private AdminReportService service;

    @Test
    @DisplayName("신고 상세는 AI 트리아지가 볼 수 있도록 게시물 전문을 함께 내려준다")
    void getReportIncludesFullPostContent() {
        when(projection.getPostContent()).thenReturn(LONG_CONTENT);
        when(cheerReportRepo.findAdminReportById(1L)).thenReturn(Optional.of(projection));

        AdminReportDto dto = service.getReport(1L);

        assertThat(dto.getPostContent()).isEqualTo(LONG_CONTENT);
        assertThat(dto.getPostPreview()).isEqualTo("가".repeat(120) + "...");
    }

    @Test
    @DisplayName("신고 목록은 전문 없이 미리보기만 내려준다")
    void getReportsOmitsFullPostContent() {
        when(projection.getPostContent()).thenReturn(LONG_CONTENT);
        when(cheerReportRepo.findForAdmin(ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenReturn(new PageImpl<>(List.of(projection)));

        AdminReportDto dto = service.getReports(null, null, null, null, 0, 20).getContent().get(0);

        assertThat(dto.getPostContent()).isNull();
    }
}
