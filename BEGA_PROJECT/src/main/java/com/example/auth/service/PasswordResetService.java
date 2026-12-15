package com.example.auth.service;

import com.example.auth.dto.PasswordResetConfirmDto;
import com.example.auth.dto.PasswordResetRequestDto;
import com.example.auth.entity.PasswordResetToken;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.PasswordResetTokenRepository;
import com.example.auth.repository.RefreshRepository;
import com.example.auth.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
@Slf4j
@RequiredArgsConstructor
public class PasswordResetService {

    private static final int RESET_TOKEN_BYTES = 32;
    private static final Duration RESET_TOKEN_TTL = Duration.ofMinutes(15);

    private final UserRepository userRepository;
    private final PasswordResetTokenRepository tokenRepository;
    private final EmailService emailService;
    private final PasswordEncoder passwordEncoder;
    private final RefreshRepository refreshRepository;
    private final AuthSecurityMonitoringService authSecurityMonitoringService;
    private final SecureRandom secureRandom = new SecureRandom();

    @Transactional
    public void requestPasswordReset(PasswordResetRequestDto request) {
        String normalizedEmail = normalizeEmail(request.getEmail());
        Optional<UserEntity> userOpt = userRepository.findByEmailForWrite(normalizedEmail);
        if (userOpt.isEmpty()) {
            authSecurityMonitoringService.recordPasswordResetSuppressed();
            log.info("Password reset request suppressed for unknown email");
            return;
        }

        UserEntity user = userOpt.get();

        // 소셜 로그인 전용 계정 체크
        if (user.getPassword() == null) {
            authSecurityMonitoringService.recordPasswordResetSuppressed();
            log.info("Password reset request suppressed for social-only account: userId={}", user.getId());
            return;
        }

        try {
            // 기존 토큰 삭제
            tokenRepository.deleteByUserId(Objects.requireNonNull(user.getId()));

            // 새 토큰 생성: raw token은 이메일로만 보내고 DB에는 SHA-256 hash만 저장한다.
            String token = generateRawToken();
            PasswordResetToken resetToken = PasswordResetToken.builder()
                    .token(hashToken(token))
                    .user(user)
                    .expiryDate(LocalDateTime.now().plus(RESET_TOKEN_TTL))
                    .used(false)
                    .build();

            tokenRepository.save(Objects.requireNonNull(resetToken));

            // 이메일 발송은 커밋 이후로 미룬다 (콜백에서 쓸 값은 effectively-final 로컬로 캡처).
            // Defer the mail send until after commit: EmailService may fall back to a synchronous SMTP
            // send, which must not run while the PESSIMISTIC_WRITE row lock is held, and nothing must
            // be sent if the transaction rolls back.
            final Long userId = user.getId();
            final String recipient = Objects.requireNonNull(user.getEmail());
            final String rawToken = token;
            final String redirect = request.getRedirect();
            sendPasswordResetEmailAfterCommit(userId, recipient, rawToken, redirect);
        } catch (RuntimeException e) {
            authSecurityMonitoringService.recordPasswordResetSuppressed();
            // 트랜잭션이 없으면 currentTransactionStatus() 가 NoTransactionException 을 던지므로 가드한다.
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            }
            log.warn("Password reset request suppressed after internal failure: userId={}", user.getId(), e);
        }
    }

    /**
     * 트랜잭션 동기화가 활성화되어 있으면 afterCommit 에서, 아니면 즉시 메일을 발송한다.
     * afterCommit 시점에는 롤백이 의미 없으므로 setRollbackOnly 는 호출하지 않고, 실패는 요청에 전파하지 않는다.
     * Sends after commit when a transaction synchronization is active, otherwise immediately.
     * Mail failures never propagate to the caller (and rollback-only is meaningless in afterCommit).
     */
    private void sendPasswordResetEmailAfterCommit(Long userId, String recipient, String rawToken, String redirect) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    sendPasswordResetEmailSafely(userId, recipient, rawToken, redirect);
                }
            });
        } else {
            sendPasswordResetEmailSafely(userId, recipient, rawToken, redirect);
        }
    }

    private void sendPasswordResetEmailSafely(Long userId, String recipient, String rawToken, String redirect) {
        try {
            emailService.sendPasswordResetEmail(recipient, rawToken, redirect);
        } catch (RuntimeException e) {
            authSecurityMonitoringService.recordPasswordResetSuppressed();
            // raw token / email 은 로그에 남기지 않는다.
            log.warn("Password reset email send failed after commit: userId={}", userId, e);
        }
    }

    @Transactional
    public void confirmPasswordReset(PasswordResetConfirmDto request) {

        // 비밀번호 일치 확인
        if (!request.getNewPassword().equals(request.getConfirmPassword())) {
            throw new IllegalArgumentException("비밀번호가 일치하지 않습니다.");
        }

        // 서비스 직접 호출도 기본 길이 정책을 우회하지 못하게 한다.
        int passwordLength = request.getNewPassword().length();
        if (passwordLength < 12 || passwordLength > 72) {
            throw new IllegalArgumentException("비밀번호는 12자 이상 72자 이하이어야 합니다.");
        }

        // Issuance and confirmation both lock user then token, so a newer request
        // cannot race with confirmation or create multiple active reset tokens.
        String tokenHash = hashToken(request.getToken());
        PasswordResetToken observedToken = tokenRepository.findByToken(tokenHash)
                .orElseThrow(() -> new IllegalArgumentException("유효하지 않은 토큰입니다."));
        Long userId = Objects.requireNonNull(observedToken.getUser().getId());
        if (userRepository.findByIdForWrite(userId).isEmpty()) {
            throw new IllegalArgumentException("유효하지 않은 토큰입니다.");
        }
        PasswordResetToken resetToken = tokenRepository.findByTokenForUpdate(tokenHash)
                .orElseThrow(() -> {
                    return new IllegalArgumentException("유효하지 않은 토큰입니다.");
                });
        if (!Objects.equals(resetToken.getUser().getId(), userId)) {
            throw new IllegalArgumentException("유효하지 않은 토큰입니다.");
        }

        // 토큰 유효성 검증
        if (resetToken.isUsed()) {
            throw new IllegalArgumentException("이미 사용된 토큰입니다.");
        }

        if (resetToken.isExpired()) {
            throw new IllegalArgumentException("만료된 토큰입니다. 다시 요청해주세요.");
        }

        // 비밀번호 변경
        UserEntity user = resetToken.getUser();
        user.setPassword(passwordEncoder.encode(request.getNewPassword()));
        user.setTokenVersion(Optional.ofNullable(user.getTokenVersion()).orElse(0) + 1);
        // 메일로 받은 재설정 링크를 완료했으므로 이메일 소유가 확인됐다 (Issue #48).
        // 다른 사람이 내 이메일로 먼저 가입해 둔 미인증 계정도 실소유자가 이 경로로 되찾을 수 있다.
        user.markEmailVerified(LocalDateTime.now());
        userRepository.save(Objects.requireNonNull(user));
        refreshRepository.deleteByEmail(user.getEmail());

        // 토큰 사용 처리
        resetToken.setUsed(true);
        resetToken.setToken("used:" + UUID.randomUUID());
        tokenRepository.save(Objects.requireNonNull(resetToken));
    }

    private String normalizeEmail(String email) {
        if (email == null) {
            return null;
        }
        return email.trim().toLowerCase();
    }

    private String generateRawToken() {
        byte[] tokenBytes = new byte[RESET_TOKEN_BYTES];
        secureRandom.nextBytes(tokenBytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes);
    }

    private String hashToken(String token) {
        try {
            byte[] hashed = MessageDigest.getInstance("SHA-256")
                    .digest(String.valueOf(token).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not available", e);
        }
    }
}
