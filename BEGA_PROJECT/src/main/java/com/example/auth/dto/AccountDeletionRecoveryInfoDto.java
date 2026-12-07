package com.example.auth.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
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
    @JsonInclude(JsonInclude.Include.ALWAYS)
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true, format = "date-time",
            description = "Scheduled deletion time in Asia/Seoul, or null when no time is recorded.")
    private String scheduledFor;
}
