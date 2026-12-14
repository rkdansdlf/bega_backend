package com.example.auth.service;

import com.example.auth.dto.BlockToggleResponse;
import com.example.auth.dto.UserFollowSummaryDto;
import com.example.auth.entity.UserBlock;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.UserBlockRepository;
import com.example.auth.repository.UserRepository;
import com.example.auth.util.HandleNormalizer;
import com.example.cheerboard.config.CurrentUser;
import com.example.profile.storage.service.ProfileImageService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class BlockService {

    private final UserBlockRepository blockRepo;
    private final UserRepository userRepo;
    private final FollowService followService;
    private final CurrentUser currentUser;
    private final ProfileImageService profileImageService;

    /**
     * 차단 토글 (차단/차단해제)
     */
    @Transactional
    public BlockToggleResponse toggleBlock(Long targetUserId) {
        UserEntity me = currentUser.get();

        // 자기 자신 차단 방지
        Long myId = Objects.requireNonNull(me.getId());
        if (myId.equals(targetUserId)) {
            throw new IllegalArgumentException("자기 자신을 차단할 수 없습니다.");
        }

        // 두 사용자 행을 고정 ID 순으로 잠가 동시 팔로우/차단 경합과 데드락을 방지한다.
        UserPair lockedUsers = lockUserPair(myId, Objects.requireNonNull(targetUserId));
        UserEntity lockedMe = lockedUsers.me();
        UserEntity target = lockedUsers.target();

        UserBlock.Id blockId = new UserBlock.Id(myId, targetUserId);

        boolean blocked;

        if (blockRepo.existsById(blockId)) {
            // 이미 차단 중이면 차단 해제
            blockRepo.deleteById(blockId);
            blocked = false;
        } else {
            // 차단
            UserBlock block = new UserBlock();
            block.setId(blockId);
            block.setBlocker(lockedMe);
            block.setBlocked(target);
            blockRepo.save(block);
            blocked = true;

            // 양방향 팔로우 관계 삭제
            followService.removeBidirectionalFollow(myId, targetUserId);
        }

        long blockedCount = blockRepo.countByBlockerId(Objects.requireNonNull(me.getId()));

        return BlockToggleResponse.builder()
                .blocked(blocked)
                .blockedCount(blockedCount)
                .build();
    }

    @Transactional
    public BlockToggleResponse toggleBlockByHandle(String handle) {
        UserEntity target = findUserByHandleOrThrow(handle);
        return toggleBlock(target.getId());
    }

    private record UserPair(UserEntity me, UserEntity target) {
    }

    private UserPair lockUserPair(Long myId, Long targetUserId) {
        Long firstId = Math.min(myId, targetUserId);
        Long secondId = Math.max(myId, targetUserId);
        Optional<UserEntity> first = userRepo.findByIdForWrite(firstId);
        Optional<UserEntity> second = userRepo.findByIdForWrite(secondId);
        UserEntity lockedMe = (myId.equals(firstId) ? first : second)
                .orElseThrow(() -> new NoSuchElementException("사용자를 찾을 수 없습니다."));
        UserEntity target = (targetUserId.equals(firstId) ? first : second)
                .orElseThrow(() -> new NoSuchElementException("사용자를 찾을 수 없습니다."));
        return new UserPair(lockedMe, target);
    }

    /**
     * 차단 여부 확인
     */
    @Transactional(readOnly = true)
    public boolean isBlocked(Long blockerId, Long blockedId) {
        return blockRepo.existsById(new UserBlock.Id(blockerId, blockedId));
    }

    /**
     * 양방향 차단 여부 확인 (상대방이 나를 차단했거나, 내가 상대방을 차단한 경우)
     */
    @Transactional(readOnly = true)
    public boolean hasBidirectionalBlock(Long userId1, Long userId2) {
        return blockRepo.existsBidirectionalBlock(userId1, userId2);
    }

    /**
     * 내가 차단한 유저 ID 목록 (게시글 필터링용)
     */
    @Transactional(readOnly = true)
    public List<Long> getBlockedIds(Long userId) {
        return blockRepo.findBlockedIdsByBlockerId(userId);
    }

    /**
     * 나를 차단한 유저 ID 목록
     */
    @Transactional(readOnly = true)
    public List<Long> getBlockerIds(Long userId) {
        return blockRepo.findBlockerIdsByBlockedId(userId);
    }

    /**
     * 내가 차단한 유저 목록 조회
     */
    @Transactional(readOnly = true)
    public Page<UserFollowSummaryDto> getBlockedUsers(Pageable pageable) {
        UserEntity me = currentUser.get();
        Page<UserEntity> blockedUsers = blockRepo.findBlockedByBlockerId(Objects.requireNonNull(me.getId()), pageable);

        return blockedUsers.map(user -> UserFollowSummaryDto.fromPrivate(
                user,
                false,
                profileImageService.getProfileImageUrlForUser(user.getId(), user.getProfileImageUrl())));
    }

    private UserEntity findUserByHandleOrThrow(String handle) {
        if (handle == null || handle.isBlank()) {
            throw new IllegalArgumentException("유효한 핸들이 필요합니다.");
        }

        return HandleNormalizer.candidates(handle).stream()
                .map(userRepo::findByHandle)
                .flatMap(Optional::stream)
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("사용자를 찾을 수 없습니다."));
    }
}
