package com.example.auth.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AccountDeletionRecoveryInfoDto {
    @Schema(nullable = true, description = "계정 삭제 예약 시각. 이미 복구된 경우 null")
    private String scheduledFor;

    @Builder.Default
    @Schema(description = "15분 이내 복구 완료 영수증이 있으면 true")
    private boolean alreadyRecovered = false;

    public AccountDeletionRecoveryInfoDto(String scheduledFor) {
        this(scheduledFor, false);
    }
}
