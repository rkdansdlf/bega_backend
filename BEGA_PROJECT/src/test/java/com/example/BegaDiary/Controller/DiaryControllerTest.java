package com.example.BegaDiary.Controller;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.example.BegaDiary.Entity.BegaDiary;
import com.example.BegaDiary.Entity.GameResponseDto;
import com.example.BegaDiary.Exception.DiaryNotFoundException;
import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.BegaDiary.Service.BegaDiaryService;
import com.example.BegaDiary.Service.BegaGameService;
import com.example.BegaDiary.Service.SeatViewService;
import com.example.auth.entity.UserEntity;
import com.example.cheerboard.storage.service.ImageService;
import com.example.common.exception.GlobalExceptionHandler;
import com.example.leaderboard.service.AchievementService;

import reactor.core.publisher.Mono;

@ExtendWith(MockitoExtension.class)
class DiaryControllerTest {

    @Mock
    private BegaDiaryService diaryService;

    @Mock
    private BegaGameService gameService;

    @Mock
    private ImageService imageService;

    @Mock
    private SeatViewService seatViewService;

    @InjectMocks
    private DiaryController diaryController;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(diaryController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void publicSeatViewsRejectsInvalidLimitsBeforeService() throws Exception {
        for (String limit : List.of("0", "101", "1000000")) {
            mockMvc.perform(get("/api/diary/seat-views").param("stadium", "잠실").param("limit", limit))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(diaryService);
    }

    @Test
    void publicSeatViewsKeepsDefaultAndAllowsUpperBoundary() throws Exception {
        when(diaryService.getSeatViewPhotos("잠실", null, 9)).thenReturn(List.of());
        when(diaryService.getSeatViewPhotos("잠실", null, 100)).thenReturn(List.of());
        mockMvc.perform(get("/api/diary/seat-views").param("stadium", "잠실"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/diary/seat-views").param("stadium", "잠실").param("limit", "100"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("인증 없이 다이어리 저장을 호출하면 표준 401 응답을 반환한다")
    void saveDiary_requiresAuthentication() throws Exception {
        mockMvc.perform(post("/api/diary/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"))
                .andExpect(jsonPath("$.message").value("인증이 필요합니다."));

        verifyNoInteractions(diaryService);
    }

    @Test
    @DisplayName("다이어리 저장 후 신규 달성한 직관 업적을 응답에 포함한다")
    void saveDiary_includesNewlyUnlockedAttendanceAchievements() throws Exception {
        BegaDiary savedDiary = BegaDiary.builder()
                .user(UserEntity.builder().id(1L).build())
                .diaryDate(java.time.LocalDate.of(2026, 3, 23))
                .mood(BegaDiary.DiaryEmoji.HAPPY)
                .type(BegaDiary.DiaryType.ATTENDED)
                .build();
        com.example.leaderboard.entity.Achievement achievement = com.example.leaderboard.entity.Achievement.builder()
                .id(1L)
                .code("FIRST_ATTENDANCE")
                .nameKo("첫 직관")
                .descriptionKo("처음으로 직관 기록을 남겼습니다!")
                .rarity(com.example.leaderboard.entity.Achievement.Rarity.COMMON)
                .build();

        when(diaryService.saveWithAttendanceAchievements(eq(1L), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new BegaDiaryService.SavedDiaryResult(savedDiary, List.of(achievement)));

        mockMvc.perform(post("/api/diary/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .principal(() -> "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unlockedAchievements[0].code").value("FIRST_ATTENDANCE"))
                .andExpect(jsonPath("$.unlockedAchievements[0].name").value("첫 직관"));
    }

    @Test
    @DisplayName("신규 업적이 없으면 unlockedAchievements 는 빈 배열이다")
    void saveDiary_returnsEmptyUnlockedAchievementsWhenNoneEarned() throws Exception {
        BegaDiary savedDiary = BegaDiary.builder()
                .user(UserEntity.builder().id(1L).build())
                .diaryDate(java.time.LocalDate.of(2026, 3, 23))
                .mood(BegaDiary.DiaryEmoji.HAPPY)
                .type(BegaDiary.DiaryType.SCHEDULED)
                .build();

        when(diaryService.saveWithAttendanceAchievements(eq(1L), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new BegaDiaryService.SavedDiaryResult(savedDiary, List.of()));

        mockMvc.perform(post("/api/diary/save")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .principal(() -> "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unlockedAchievements").isEmpty());
    }

    @Test
    @DisplayName("예상 밖 이미지 업로드 실패는 표준 IMAGE_PROCESSING_ERROR 응답으로 감싼다")
    void uploadImages_wrapsUnexpectedFailures() throws Exception {
        when(diaryService.getOwnedDiaryEntity(1L, 1L)).thenReturn(ownedDiary(1L));
        when(imageService.uploadDiaryImages(eq(1L), eq(1L), anyList()))
                .thenReturn(Mono.error(new RuntimeException("upload failed")));

        mockMvc.perform(multipart("/api/diary/{id}/images", 1L)
                        .file(imageFile())
                        .principal(() -> "1"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("IMAGE_PROCESSING_ERROR"))
                .andExpect(jsonPath("$.message").value("서버 오류가 발생했습니다. 잠시 후 다시 시도해주세요."));

        verifyNoInteractions(seatViewService);
    }

    @Test
    @DisplayName("본인 소유가 아닌 다이어리 이미지 업로드는 스토리지 호출 전에 404로 중단한다")
    void uploadImages_rejectsNonOwnedDiaryBeforeStorageUpload() throws Exception {
        when(diaryService.getOwnedDiaryEntity(1L, 1L)).thenThrow(new DiaryNotFoundException(1L));

        mockMvc.perform(multipart("/api/diary/{id}/images", 1L)
                        .file(imageFile())
                        .principal(() -> "1"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("DIARY_NOT_FOUND"));

        verifyNoInteractions(imageService, seatViewService);
    }

    @Test
    @DisplayName("잘못된 sourceTypes 값은 표준 400 응답을 반환한다")
    void uploadImages_rejectsInvalidSourceTypes() throws Exception {
        when(diaryService.getOwnedDiaryEntity(1L, 1L)).thenReturn(ownedDiary(1L));

        mockMvc.perform(multipart("/api/diary/{id}/images", 1L)
                        .file(imageFile())
                        .param("sourceTypes", "invalid")
                        .principal(() -> "1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("INVALID_SEAT_VIEW_SOURCE_TYPE"))
                .andExpect(jsonPath("$.message").value("sourceTypes 값이 올바르지 않습니다: invalid"));

        verifyNoInteractions(imageService, seatViewService);
    }

    @Test
    void uploadImages_rejectsSeatmapSourceBeforeStorageUpload() throws Exception {
        when(diaryService.getOwnedDiaryEntity(1L, 1L)).thenReturn(ownedDiary(1L));
        mockMvc.perform(multipart("/api/diary/{id}/images", 1L)
                        .file(imageFile())
                        .file(imageFile())
                        .param("sourceTypes", "DIARY_UPLOAD", "SEATMAP_UPLOAD")
                        .principal(() -> "1"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(imageService, seatViewService);
    }

    @Test
    @DisplayName("경기장 값이 null이어도 경기 목록 조회는 200 응답을 반환한다")
    void getGamesByDate_allowsNullStadium() throws Exception {
        when(gameService.getGamesByDate(java.time.LocalDate.of(2026, 3, 23)))
                .thenReturn(List.of(GameResponseDto.builder()
                        .id(77L)
                        .homeTeam("LG 트윈스")
                        .awayTeam("기아 타이거즈")
                        .stadium(null)
                        .score("3-2")
                        .date("2026-03-23")
                        .build()));

        mockMvc.perform(get("/api/diary/games")
                        .param("date", "2026-03-23"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(77L))
                .andExpect(jsonPath("$[0].homeTeam").value("LG 트윈스"))
                .andExpect(jsonPath("$[0].awayTeam").value("기아 타이거즈"))
                .andExpect(jsonPath("$[0].stadium").isEmpty())
                .andExpect(jsonPath("$[0].score").value("3-2"))
                .andExpect(jsonPath("$[0].date").value("2026-03-23"));
    }

    @Test
    @DisplayName("잘못된 날짜 형식은 표준 validation 400 응답을 반환한다")
    void getGamesByDate_rejectsInvalidDateFormat() throws Exception {
        mockMvc.perform(get("/api/diary/games")
                        .param("date", "bad-date"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors.date").value("date 값 형식이 올바르지 않습니다."));
    }

    private BegaDiary ownedDiary(Long userId) {
        return BegaDiary.builder()
                .user(UserEntity.builder().id(userId).build())
                .build();
    }

    private MockMultipartFile imageFile() {
        return new MockMultipartFile("images", "seat.webp", "image/webp", "image".getBytes());
    }
}
