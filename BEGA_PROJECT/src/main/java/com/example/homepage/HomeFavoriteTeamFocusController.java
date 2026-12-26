package com.example.homepage;

import com.example.common.dto.ApiResponse;
import com.example.common.web.AuthenticatedUserIds;
import com.example.kbo.util.KstDates;
import java.time.Clock;
import java.time.LocalDate;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/home")
@RequiredArgsConstructor
public class HomeFavoriteTeamFocusController {

    private final HomeFavoriteTeamFocusService homeFavoriteTeamFocusService;

    @Setter(AccessLevel.PACKAGE)
    private Clock clock = Clock.systemUTC();

    @GetMapping("/favorite-team-focus")
    public ResponseEntity<ApiResponse<HomeFavoriteTeamFocusDto>> getFavoriteTeamFocus(
            @AuthenticationPrincipal Long userId,
            @RequestParam(name = "date", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        Long authenticatedUserId = AuthenticatedUserIds.require(userId, "로그인이 필요한 요청입니다.");
        LocalDate targetDate = HomeRequestBounds.requireSupportedDate(date != null ? date : KstDates.today(clock));
        HomeFavoriteTeamFocusDto response =
                homeFavoriteTeamFocusService.getFavoriteTeamFocus(authenticatedUserId, targetDate);
        return ResponseEntity.ok(ApiResponse.success("응원팀 경기 포커스 정보를 조회했습니다.", response));
    }
}
