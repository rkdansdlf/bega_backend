package com.example.cheerboard.dto;

import com.example.cheerboard.domain.CheerPost;
import com.example.cheerboard.validation.CheerContentBounds;
import jakarta.validation.constraints.NotBlank;
import io.swagger.v3.oas.annotations.media.Schema;

// 게시글 수정을 위한 데이터 전송 객체 (DTO)
public record UpdatePostReq(
                // title removed
                @NotBlank(message = "내용은 필수입니다.")
                @CheerContentBounds
                @Schema(description = "최대 5,000 Unicode code point 및 UTF-8 20KB", maxLength = 5000)
                String content,
                java.util.List<String> images,
                CheerPost.ShareMode shareMode,
                String sourceUrl,
                String sourceTitle,
                String sourceAuthor,
                String sourceLicense,
                String sourceLicenseUrl,
                String sourceChangedNote,
                String sourceSnapshotType) {
        public UpdatePostReq(String content) {
                this(content, null, null, null, null, null, null, null, null, null);
        }
}
