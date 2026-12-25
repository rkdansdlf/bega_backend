package com.example.BegaDiary.Service;

import com.example.BegaDiary.Entity.BegaDiary;
import com.example.BegaDiary.Entity.DiaryResponseDto;
import com.example.BegaDiary.Exception.DiaryNotFoundException;
import com.example.BegaDiary.Repository.BegaDiaryRepository;
import com.example.cheerboard.storage.service.ImageService;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@Slf4j
public class BegaDiaryQueryService {

    private final BegaDiaryRepository diaryRepository;
    private final ImageService imageService;

    public List<DiaryResponseDto> getAllDiaries(Long userId) {
        if (userId == null) {
            throw new IllegalArgumentException("User ID cannot be null");
        }
        List<BegaDiary> diaries = this.diaryRepository.findByUserId(userId);

        List<List<String>> signedUrlsByDiary = resolveDiarySignedUrls(diaries);
        List<DiaryResponseDto> responses = new ArrayList<>(diaries.size());
        for (int index = 0; index < diaries.size(); index++) {
            responses.add(DiaryResponseDto.from(diaries.get(index), signedUrlsByDiary.get(index)));
        }

        return Objects.requireNonNull(responses);
    }

    public BegaDiary getDiaryEntityById(Long id) {
        if (id == null) {
            throw new IllegalArgumentException("Diary ID cannot be null");
        }
        return this.diaryRepository.findById(id)
                .orElseThrow(() -> new DiaryNotFoundException(id));
    }

    public BegaDiary getOwnedDiaryEntity(Long id, Long userId) {
        return requireOwnedDiary(id, userId);
    }

    public DiaryResponseDto getDiaryById(Long id, Long userId) {
        if (id == null) {
            throw new IllegalArgumentException("Diary ID cannot be null");
        }
        BegaDiary diary = requireOwnedDiary(id, userId);

        List<List<String>> signedUrls = resolveDiarySignedUrls(List.of(diary));
        return Objects.requireNonNull(DiaryResponseDto.from(diary, signedUrls.isEmpty() ? null : signedUrls.get(0)));
    }

    BegaDiary requireOwnedDiary(Long diaryId, Long userId) {
        if (diaryId == null) {
            throw new IllegalArgumentException("Diary ID cannot be null");
        }
        if (userId == null) {
            throw new DiaryNotFoundException(diaryId);
        }
        return diaryRepository.findByIdAndUserId(diaryId, userId)
                .orElseThrow(() -> new DiaryNotFoundException(diaryId));
    }

    BegaDiary requireOwnedDiaryForUpdate(Long diaryId, Long userId) {
        if (diaryId == null) {
            throw new IllegalArgumentException("Diary ID cannot be null");
        }
        if (userId == null) {
            throw new DiaryNotFoundException(diaryId);
        }
        return diaryRepository.findOwnedByIdForUpdate(diaryId, userId)
                .orElseThrow(() -> new DiaryNotFoundException(diaryId));
    }

    private List<List<String>> resolveDiarySignedUrls(List<BegaDiary> diaries) {
        List<List<String>> resolved = new ArrayList<>(diaries.size());

        for (int index = 0; index < diaries.size(); index++) {
            BegaDiary diary = diaries.get(index);
            List<String> photoUrls = diary.getPhotoUrls();
            int photoCount = photoUrls == null ? 0 : photoUrls.size();
            resolved.add(new ArrayList<>());
            if (photoCount <= 0) {
                continue;
            }

            Long ownerUserId = diary.getUser() != null ? diary.getUser().getId() : null;
            try {
                List<String> signedUrls = imageService
                        .getDiaryImageSignedUrls(photoUrls, ownerUserId, diary.getId())
                        .block();
                resolved.set(index, signedUrls == null ? new ArrayList<>() : new ArrayList<>(signedUrls));
            } catch (Exception e) {
                log.error("다이어리 이미지 Signed URL 생성 실패: diaryId={}, error={}",
                        diary.getId(), e.getMessage(), e);
                resolved.set(index, new ArrayList<>());
            }
        }

        return resolved;
    }
}
