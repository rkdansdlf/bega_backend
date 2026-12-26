package com.example.admin.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AdminReportDto {
    private Long id;
    private Long postId;
    private String postPreview;
    /** 게시물 전문. 상세 조회에서만 채워지고 목록·처리 응답에서는 null 입니다. */
    private String postContent;
    private Long reporterId;
    private String reporterHandle;
    private String reason;
    private String description;
    private String status;
    private String adminAction;
    private String adminMemo;
    private Long handledBy;
    private LocalDateTime handledAt;
    private String evidenceUrl;
    private String requestedAction;
    private String appealStatus;
    private String appealReason;
    private Integer appealCount;
    private LocalDateTime createdAt;
}
