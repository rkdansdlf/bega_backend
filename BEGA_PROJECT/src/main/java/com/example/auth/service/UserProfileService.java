package com.example.auth.service;

import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.auth.dto.PublicUserProfileDto;
import com.example.auth.entity.UserEntity;
import com.example.auth.entity.UserFollow;
import com.example.auth.repository.UserBlockRepository;
import com.example.auth.repository.UserFollowRepository;
import com.example.auth.repository.UserProviderRepository;
import com.example.auth.repository.UserRepository;
import com.example.auth.util.HandleNormalizer;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.TeamNotFoundException;
import com.example.common.exception.UserNotFoundException;
import com.example.kbo.entity.TeamEntity;
import com.example.kbo.repository.TeamRepository;
import com.example.kbo.util.TeamCodeNormalizer;
import com.example.media.entity.MediaDomain;
import com.example.media.service.MediaLinkService;
import com.example.mypage.dto.UserProfileDto;
import com.example.mypage.dto.UserProviderDto;
import com.example.profile.storage.service.ProfileImageService;

@Service
public class UserProfileService {

    private static final Logger log = LoggerFactory.getLogger(UserProfileService.class);

    private final UserRepository userRepository;
    private final TeamRepository teamRepository;
    private final UserFollowRepository userFollowRepository;
    private final UserBlockRepository userBlockRepository;
    private final UserProviderRepository userProviderRepository;
    private final ProfileImageService profileImageService;
    private final MediaLinkService mediaLinkService;
    private final AccountSecurityService accountSecurityService;

    public UserProfileService(
            UserRepository userRepository,
            TeamRepository teamRepository,
            UserFollowRepository userFollowRepository,
            UserBlockRepository userBlockRepository,
            UserProviderRepository userProviderRepository,
            ProfileImageService profileImageService,
            MediaLinkService mediaLinkService,
            AccountSecurityService accountSecurityService) {
        this.userRepository = userRepository;
        this.teamRepository = teamRepository;
        this.userFollowRepository = userFollowRepository;
        this.userBlockRepository = userBlockRepository;
        this.userProviderRepository = userProviderRepository;
        this.profileImageService = profileImageService;
        this.mediaLinkService = mediaLinkService;
        this.accountSecurityService = accountSecurityService;
    }

    /**
     * 프로필 업데이트
     */
    @Transactional
    public UserEntity updateProfile(@NonNull Long id, @NonNull UserProfileDto updateDto) {
        UserEntity user = findUserByIdForUpdate(id);

        updateUserName(user, updateDto.getName());
        updateProfileImage(user, updateDto.getProfileImageUrl());
        updateFavoriteTeam(user, updateDto.getFavoriteTeam());
        updateBio(user, updateDto.getBio());

        return userRepository.save(Objects.requireNonNull(user));
    }

    /**
     * 연동된 소셜 계정 목록 조회
     */
    @Transactional(readOnly = true)
    public List<UserProviderDto> getConnectedProviders(Long userId) {
        return userProviderRepository.findByUserId(userId).stream()
                .map(provider -> UserProviderDto.builder()
                        .provider(provider.getProvider())
                        .providerId(provider.getProviderId())
                        .email(provider.getEmail())
                        .connectedAt(provider.getConnectedAt() != null
                                ? DateTimeFormatter.ISO_INSTANT.format(provider.getConnectedAt())
                                : null)
                        .build())
                .collect(Collectors.toList());
    }

    /**
     * 소셜 계정 연동 해제
     */
    @Transactional
    public void unlinkProvider(Long userId, String provider) {
        // 최소 1개의 로그인 방식은 남겨둬야 함 (비밀번호가 있거나, 다른 연동 계정이 있어야 함)
        UserEntity user = findUserByIdForUpdate(Objects.requireNonNull(userId));
        boolean hasPassword = user.getPassword() != null && !user.getPassword().startsWith("oauth2_user");

        long linkedCount = userProviderRepository.findByUserId(userId).size();

        if (!hasPassword && linkedCount <= 1) {
            throw new BadRequestBusinessException(
                    "LOGIN_METHOD_REQUIRED",
                    "최소 하나의 로그인 방식(비밀번호 또는 소셜 연동)이 존재해야 합니다.");
        }

        userProviderRepository.deleteByUserIdAndProvider(userId, provider);
        accountSecurityService.recordProviderUnlinked(userId, provider);
        log.info("Unlinked info for user ID: {}, provider: {}", userId, provider);
    }

    /**
     * 사용자가 카카오 또는 네이버로 연동되어 있는지 확인 (메이트 인증용)
     */
    @Transactional(readOnly = true)
    public boolean isSocialVerified(Long userId) {
        return userProviderRepository.findByUserId(userId).stream()
                .anyMatch(p -> "kakao".equalsIgnoreCase(p.getProvider()) || "naver".equalsIgnoreCase(p.getProvider()));
    }

    /**
     * 공개 프로필 조회 (핸들 기준)
     */
    @Transactional(readOnly = true)
    public PublicUserProfileDto getPublicUserProfileByHandle(String handle, Long currentUserId) {
        UserEntity user = findUserByHandleOrThrow(handle);
        validatePublicProfileAccess(user, currentUserId);
        return toPublicUserProfile(user);
    }

    @Transactional(readOnly = true)
    public Long getUserIdByHandle(String handle) {
        return findUserByHandleOrThrow(handle).getId();
    }

    private UserEntity findUserByIdForUpdate(@NonNull Long id) {
        return userRepository.findByIdForWrite(id)
                .orElseThrow(() -> new UserNotFoundException(id));
    }

    private void updateUserName(UserEntity user, String name) {
        user.setName(name);
    }

    private void updateProfileImage(UserEntity user, String imageUrl) {
        if (imageUrl == null || imageUrl.isEmpty()) {
            return;
        }

        String currentPath = profileImageService.normalizeProfileStoragePath(user.getProfileImageUrl());
        String requestedPath = profileImageService.normalizeProfileStoragePath(imageUrl);
        if (Objects.equals(currentPath, requestedPath)) {
            if (MediaDomain.PROFILE.isManagedPath(requestedPath)) {
                MediaLinkService.ProfileLinkResult linkResult = mediaLinkService.syncProfileLinks(user.getId(), requestedPath);
                user.setProfileImageUrl(linkResult.profileObjectKey());
                user.setProfileFeedImageUrl(linkResult.profileFeedObjectKey());
            } else {
                user.setProfileImageUrl(requestedPath);
            }
            return;
        }
        String resolvedCurrentUrl = profileImageService.getProfileImageUrlForUser(user.getId(), user.getProfileImageUrl());
        if (Objects.equals(resolvedCurrentUrl, imageUrl)) {
            return;
        }

        String normalizedPath = profileImageService.normalizeProfileStoragePathForUser(user.getId(), imageUrl);
        MediaLinkService.ProfileLinkResult linkResult = mediaLinkService.syncProfileLinks(user.getId(), normalizedPath);
        user.setProfileImageUrl(linkResult.profileObjectKey() != null ? linkResult.profileObjectKey() : normalizedPath);
        user.setProfileFeedImageUrl(linkResult.profileFeedObjectKey());
    }

    private void updateBio(UserEntity user, String bio) {
        // null이거나 빈 문자열이면 업데이트 (삭제 가능)
        if (bio != null) {
            String trimmedBio = bio.trim();
            if (trimmedBio.length() > 500) {
                trimmedBio = trimmedBio.substring(0, 500);
            }
            user.setBio(trimmedBio);
        }
    }

    /**
     * 응원팀 업데이트 (관리자가 아닌 경우에만 팀 확인)
     */
    private void updateFavoriteTeam(UserEntity user, String teamId) {
        if (teamId != null && !teamId.trim().isEmpty()) {
            String normalizedTeamId = TeamCodeNormalizer.normalize(teamId);
            TeamEntity team = teamRepository.findByTeamIdAndIsActive(normalizedTeamId, true)
                    .orElseThrow(() -> new TeamNotFoundException(teamId));
            user.setFavoriteTeam(team);
        } else {
            user.setFavoriteTeam(null);
        }
        // 팀 변경 시 role은 변경하지 않음 (ADMIN/USER 유지)
    }

    private PublicUserProfileDto toPublicUserProfile(UserEntity user) {
        return PublicUserProfileDto.builder()
                .name(user.getName())
                .handle(user.getHandle())
                .favoriteTeam(user.getFavoriteTeamId())
                .profileImageUrl(resolvePublicProfileImageUrl(user.getId(), user.getProfileImageUrl()))
                .bio(user.getBio())
                .cheerPoints(user.getCheerPoints())
                .build();
    }

    private UserEntity findUserByHandleOrThrow(String handle) {
        return HandleNormalizer.candidates(handle).stream()
                .map(userRepository::findByHandle)
                .flatMap(Optional::stream)
                .findFirst()
                .orElseThrow(() -> new UserNotFoundException("handle", handle));
    }

    private void validatePublicProfileAccess(UserEntity target, Long currentUserId) {
        Long targetUserId = target.getId();
        if (targetUserId == null) {
            throw new UserNotFoundException("userId", "null");
        }

        if (currentUserId != null && currentUserId.equals(targetUserId)) {
            return;
        }

        if (currentUserId != null && userBlockRepository.existsBidirectionalBlock(currentUserId, targetUserId)) {
            throw new AccessDeniedException("차단 관계인 사용자의 프로필은 조회할 수 없습니다.");
        }

        if (!target.isPrivateAccount()) {
            return;
        }

        if (currentUserId != null
                && userFollowRepository.existsById(new UserFollow.Id(currentUserId, targetUserId))) {
            return;
        }

        throw new AccessDeniedException("비공개 계정의 프로필은 팔로워만 조회할 수 있습니다.");
    }

    private String resolvePublicProfileImageUrl(Long ownerUserId, String profileImageUrl) {
        if (profileImageUrl == null || profileImageUrl.isBlank()) {
            return null;
        }
        try {
            return profileImageService.getProfileImageUrlForUser(ownerUserId, profileImageUrl);
        } catch (Exception e) {
            log.warn("Failed to resolve public profile image URL: {}", e.getMessage());
            return null;
        }
    }
}
