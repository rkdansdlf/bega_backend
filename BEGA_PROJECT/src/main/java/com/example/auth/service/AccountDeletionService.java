package com.example.auth.service;

import com.example.auth.dto.AccountDeletionRecoveryInfoDto;
import com.example.auth.entity.AccountDeletionToken;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.AccountDeletionTokenRepository;
import com.example.auth.repository.RefreshRepository;
import com.example.auth.repository.UserRepository;
import com.example.auth.util.AccountStatusUtil;
import com.example.cheerboard.repo.CheerPostRepo;
import com.example.cheerboard.service.CheerPurgeCoordination;
import com.example.common.exception.BadRequestBusinessException;
import com.example.common.exception.InvalidCredentialsException;
import com.example.common.exception.UserNotFoundException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Slf4j
public class AccountDeletionService {

    private static final int ACCOUNT_DELETION_GRACE_DAYS = 7;
    private static final String ACCOUNT_SETTINGS_REDIRECT_PATH = "/mypage?view=accountSettings";

    private final UserRepository userRepository;
    private final RefreshRepository refreshRepository;
    private final AccountDeletionTokenRepository accountDeletionTokenRepository;
    private final PasswordEncoder passwordEncoder;
    private final EmailService emailService;
    private final AccountSecurityService accountSecurityService;
    private final AccountDeletionFinalizationService accountDeletionFinalizationService;
    private final CheerPostRepo cheerPostRepo;
    private final com.example.media.repository.MediaAssetRepository mediaAssetRepository;

    @Value("${app.auth.account-deletion.hash-new-tokens:true}")
    private boolean hashNewTokens = true;

    public AccountDeletionService(
            UserRepository userRepository,
            RefreshRepository refreshRepository,
            AccountDeletionTokenRepository accountDeletionTokenRepository,
            PasswordEncoder passwordEncoder,
            EmailService emailService,
            AccountSecurityService accountSecurityService,
            AccountDeletionFinalizationService accountDeletionFinalizationService,
            CheerPostRepo cheerPostRepo,
            com.example.media.repository.MediaAssetRepository mediaAssetRepository) {
        this.userRepository = userRepository;
        this.refreshRepository = refreshRepository;
        this.accountDeletionTokenRepository = accountDeletionTokenRepository;
        this.passwordEncoder = passwordEncoder;
        this.emailService = emailService;
        this.accountSecurityService = accountSecurityService;
        this.accountDeletionFinalizationService = accountDeletionFinalizationService;
        this.cheerPostRepo = cheerPostRepo;
        this.mediaAssetRepository = mediaAssetRepository;
    }

    @Transactional
    public LocalDateTime scheduleAccountDeletion(Long userId, String password) {
        UserEntity user = userRepository.findByIdForWrite(userId)
                .orElseThrow(() -> new UserNotFoundException(userId));

        if (user.isPendingDeletion() && user.getDeletionScheduledFor() != null
                && user.getDeletionScheduledFor().isAfter(LocalDateTime.now())) {
            throw new BadRequestBusinessException("ACCOUNT_DELETION_ALREADY_SCHEDULED", "이미 계정 삭제가 예약되어 있습니다.");
        }

        if (!user.isEnabled()) {
            throw new BadRequestBusinessException("ACCOUNT_DISABLED", "비활성화된 계정은 삭제를 예약할 수 없습니다.");
        }

        if (!user.isOAuth2User()) {
            if (password == null || password.isEmpty()) {
                throw new BadRequestBusinessException("PASSWORD_REQUIRED", "비밀번호를 입력해주세요.");
            }
            if (user.getPassword() == null) {
                throw new BadRequestBusinessException("PASSWORD_NOT_SET", "비밀번호가 설정되어 있지 않습니다.");
            }
            if (!passwordEncoder.matches(password, user.getPassword())) {
                throw new InvalidCredentialsException("비밀번호가 일치하지 않습니다.");
            }
        }

        CheerPurgeCoordination.assertNoStartedPurge(cheerPostRepo, userId);
        CheerPurgeCoordination.assertNoOwnedReservedAssets(mediaAssetRepository, userId);

        LocalDateTime now = LocalDateTime.now();
        LocalDateTime scheduledFor = now.plusDays(ACCOUNT_DELETION_GRACE_DAYS);
        String token = UUID.randomUUID().toString();

        user.setPendingDeletion(true);
        user.setDeletionRequestedAt(now);
        user.setDeletionScheduledFor(scheduledFor);
        user.setEnabled(false);
        user.setTokenVersion(Optional.ofNullable(user.getTokenVersion()).orElse(0) + 1);
        userRepository.save(user);

        refreshRepository.deleteByEmail(user.getEmail());
        accountDeletionTokenRepository.deleteByUser_Id(user.getId());
        accountDeletionTokenRepository.save(AccountDeletionToken.builder()
                .token(hashNewTokens ? hashRecoveryToken(token) : token)
                .user(user)
                .expiryDate(scheduledFor)
                .used(false)
                .build());

        emailService.sendAccountDeletionRecoveryEmail(
                user.getEmail(),
                token,
                scheduledFor,
                ACCOUNT_SETTINGS_REDIRECT_PATH);
        accountSecurityService.recordAccountDeletionScheduled(user.getId(), scheduledFor);

        return scheduledFor;
    }

    @Transactional(readOnly = true)
    public AccountDeletionRecoveryInfoDto getRecoveryInfo(String token) {
        AccountDeletionToken deletionToken = validateRecoveryToken(token);
        LocalDateTime scheduledFor = deletionToken.getUser().getDeletionScheduledFor();
        return AccountDeletionRecoveryInfoDto.builder()
                .scheduledFor(scheduledFor == null ? null : DateTimeFormatter.ISO_OFFSET_DATE_TIME
                        .format(scheduledFor.atZone(ZoneId.of("Asia/Seoul"))))
                .build();
    }

    @Transactional
    public void recoverAccount(String token) {
        String storedToken = resolveStoredToken(token);
        Long userId = accountDeletionTokenRepository.findUserIdByToken(storedToken)
                .or(() -> legacyFallback(storedToken, token)
                        .flatMap(accountDeletionTokenRepository::findUserIdByToken))
                .orElseThrow(() -> new BadRequestBusinessException("INVALID_RECOVERY_LINK", "유효하지 않은 복구 링크입니다."));
        UserEntity user = userRepository.findByIdForWrite(userId)
                .orElseThrow(() -> new UserNotFoundException(userId));
        AccountDeletionToken deletionToken = accountDeletionTokenRepository
                .findByTokenAndUser_Id(storedToken, userId)
                .or(() -> legacyFallback(storedToken, token)
                        .flatMap(digest -> accountDeletionTokenRepository.findByTokenAndUser_Id(digest, userId)))
                .orElseThrow(() -> new BadRequestBusinessException("INVALID_RECOVERY_LINK", "유효하지 않은 복구 링크입니다."));
        validateRecoveryState(deletionToken, user, LocalDateTime.now());
        if (user.getDeletionScheduledFor() == null) {
            throw new BadRequestBusinessException(
                    "RECOVERABLE_DELETION_NOT_FOUND",
                    "복구 가능한 계정 삭제 예약을 찾을 수 없습니다.");
        }
        // A locked account must not be reactivated from an emailed link: the lock is what stops the account.
        if (!AccountStatusUtil.isAccountUsable(user)) {
            if (user.getLockExpiresAt() != null) {
                // Temporary lock (e.g. failed-login lockout): it lifts on its own, so tell the user to retry later.
                // The error code stays the same, and the token is still not consumed.
                throw new BadRequestBusinessException("RECOVERY_ACCOUNT_LOCKED",
                        "계정이 일시적으로 잠겨 있습니다. 잠금이 풀린 뒤 다시 시도해 주세요.");
            }
            throw new BadRequestBusinessException("RECOVERY_ACCOUNT_LOCKED", "잠긴 계정은 복구할 수 없습니다.");
        }

        user.setPendingDeletion(false);
        user.setDeletionRequestedAt(null);
        user.setDeletionScheduledFor(null);
        user.setEnabled(true);
        user.setTokenVersion(Optional.ofNullable(user.getTokenVersion()).orElse(0) + 1);
        userRepository.save(user);

        accountDeletionTokenRepository.deleteByUser_Id(user.getId());
        accountSecurityService.recordAccountDeletionCancelled(user.getId());
    }

    public void finalizeDueDeletions() {
        LocalDateTime cutoff = LocalDateTime.now();
        List<Long> dueUserIds = userRepository.findDuePendingDeletionUserIds(cutoff);
        for (Long userId : dueUserIds) {
            try {
                accountDeletionFinalizationService.finalizeIfDue(userId, cutoff);
            } catch (RuntimeException e) {
                log.error("Failed to finalize pending account deletion for userId={}", userId, e);
            }
        }
    }

    private AccountDeletionToken validateRecoveryToken(String token) {
        String storedToken = resolveStoredToken(token);
        AccountDeletionToken deletionToken = accountDeletionTokenRepository.findByToken(storedToken)
                .or(() -> legacyFallback(storedToken, token)
                        .flatMap(accountDeletionTokenRepository::findByToken))
                .orElseThrow(() -> new BadRequestBusinessException("INVALID_RECOVERY_LINK", "유효하지 않은 복구 링크입니다."));
        validateRecoveryState(deletionToken, deletionToken.getUser(), LocalDateTime.now());
        return deletionToken;
    }

    private String resolveStoredToken(String token) {
        // Previously issued links contain canonical UUIDs. Restricting the fallback
        // prevents a leaked stored digest from being replayed as a legacy token.
        if (token == null || !token.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw new BadRequestBusinessException("INVALID_RECOVERY_LINK", "유효하지 않은 복구 링크입니다.");
        }
        String digest = hashRecoveryToken(token);
        return accountDeletionTokenRepository.findByToken(digest).isPresent() ? digest : token;
    }

    private static String hashRecoveryToken(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static Optional<String> legacyFallback(String storedToken, String rawToken) {
        return storedToken.equals(rawToken) ? Optional.of(hashRecoveryToken(rawToken)) : Optional.empty();
    }

    private void validateRecoveryState(
            AccountDeletionToken deletionToken,
            UserEntity user,
            LocalDateTime now) {
        if (deletionToken.isUsed()) {
            throw new BadRequestBusinessException("RECOVERY_LINK_ALREADY_USED", "이미 사용된 복구 링크입니다.");
        }
        if (deletionToken.getExpiryDate() == null || !deletionToken.getExpiryDate().isAfter(now)) {
            throw new BadRequestBusinessException("RECOVERY_LINK_EXPIRED", "복구 링크가 만료되었습니다.");
        }
        if (user == null || user.getId() == null || !user.isPendingDeletion()
                || (user.getDeletionScheduledFor() != null && !user.getDeletionScheduledFor().isAfter(now))) {
            throw new BadRequestBusinessException(
                    "RECOVERABLE_DELETION_NOT_FOUND",
                    "복구 가능한 계정 삭제 예약을 찾을 수 없습니다.");
        }
    }
}
