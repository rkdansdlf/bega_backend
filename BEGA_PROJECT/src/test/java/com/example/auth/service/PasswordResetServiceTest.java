package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.auth.dto.PasswordResetConfirmDto;
import com.example.auth.dto.PasswordResetRequestDto;
import com.example.auth.entity.PasswordResetToken;
import com.example.auth.entity.UserEntity;
import com.example.auth.repository.PasswordResetTokenRepository;
import com.example.auth.repository.RefreshRepository;
import com.example.auth.repository.UserRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@ExtendWith(MockitoExtension.class)
class PasswordResetServiceTest {

    @InjectMocks
    private PasswordResetService passwordResetService;

    @Mock
    private UserRepository userRepository;

    @Mock
    private PasswordResetTokenRepository tokenRepository;

    @Mock
    private EmailService emailService;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private RefreshRepository refreshRepository;

    @Mock
    private AuthSecurityMonitoringService authSecurityMonitoringService;

    @Test
    void requestPasswordReset_suppressesUnknownEmail() {
        when(userRepository.findByEmailForWrite("missing@example.com")).thenReturn(Optional.empty());

        assertThatCode(() -> passwordResetService.requestPasswordReset(
                new PasswordResetRequestDto("missing@example.com", null)))
                .doesNotThrowAnyException();

        verify(authSecurityMonitoringService).recordPasswordResetSuppressed();
        verify(tokenRepository, never()).save(any());
        verify(emailService, never()).sendPasswordResetEmail(any(), any(), any());
    }

    @Test
    void requestPasswordReset_suppressesSocialOnlyAccount() {
        UserEntity socialUser = UserEntity.builder()
                .id(11L)
                .uniqueId(UUID.randomUUID())
                .email("social@example.com")
                .role("ROLE_USER")
                .name("social")
                .handle("@social")
                .password(null)
                .build();
        when(userRepository.findByEmailForWrite("social@example.com")).thenReturn(Optional.of(socialUser));

        assertThatCode(() -> passwordResetService.requestPasswordReset(
                new PasswordResetRequestDto("social@example.com", null)))
                .doesNotThrowAnyException();

        verify(authSecurityMonitoringService).recordPasswordResetSuppressed();
        verify(tokenRepository, never()).save(any());
        verify(emailService, never()).sendPasswordResetEmail(any(), any(), any());
    }

    @Test
    void requestPasswordReset_forwardsRedirectToEmailLink() {
        UserEntity user = UserEntity.builder()
                .id(12L)
                .uniqueId(UUID.randomUUID())
                .email("user@example.com")
                .role("ROLE_USER")
                .name("user")
                .handle("@user")
                .password("hashed-password")
                .build();
        ArgumentCaptor<PasswordResetToken> tokenCaptor = ArgumentCaptor.forClass(PasswordResetToken.class);
        ArgumentCaptor<String> rawTokenCaptor = ArgumentCaptor.forClass(String.class);
        LocalDateTime beforeRequest = LocalDateTime.now();

        when(userRepository.findByEmailForWrite("user@example.com")).thenReturn(Optional.of(user));

        passwordResetService.requestPasswordReset(
                new PasswordResetRequestDto("user@example.com", "/mypage?view=accountSettings"));

        verify(tokenRepository).deleteByUserId(12L);
        verify(tokenRepository).save(tokenCaptor.capture());
        verify(emailService).sendPasswordResetEmail(
                eq("user@example.com"),
                rawTokenCaptor.capture(),
                eq("/mypage?view=accountSettings"));

        PasswordResetToken savedToken = tokenCaptor.getValue();
        String rawToken = rawTokenCaptor.getValue();
        assertThat(rawToken).matches("[A-Za-z0-9_-]{43}");
        assertThat(savedToken.getToken()).isEqualTo(sha256Hex(rawToken));
        assertThat(savedToken.getToken()).doesNotContain(rawToken);
        assertThat(savedToken.getExpiryDate()).isAfterOrEqualTo(beforeRequest.plusMinutes(15).minusSeconds(1));
        assertThat(savedToken.getExpiryDate()).isBeforeOrEqualTo(LocalDateTime.now().plusMinutes(15).plusSeconds(1));
    }

    @Test
    void requestPasswordReset_withActiveSynchronization_sendsMailOnlyAfterCommit() {
        UserEntity user = passwordUser(31L, "sync@example.com");
        when(userRepository.findByEmailForWrite("sync@example.com")).thenReturn(Optional.of(user));

        TransactionSynchronizationManager.initSynchronization();
        try {
            passwordResetService.requestPasswordReset(
                    new PasswordResetRequestDto("sync@example.com", "/mypage"));

            verify(tokenRepository).deleteByUserId(31L);
            verify(tokenRepository).save(any(PasswordResetToken.class));
            verify(emailService, never()).sendPasswordResetEmail(any(), any(), any());
            List<TransactionSynchronization> synchronizations =
                    TransactionSynchronizationManager.getSynchronizations();
            assertThat(synchronizations).hasSize(1);

            synchronizations.get(0).afterCommit();

            ArgumentCaptor<String> rawTokenCaptor = ArgumentCaptor.forClass(String.class);
            verify(emailService, times(1)).sendPasswordResetEmail(
                    eq("sync@example.com"), rawTokenCaptor.capture(), eq("/mypage"));
            assertThat(rawTokenCaptor.getValue()).matches("[A-Za-z0-9_-]{43}");
            verify(authSecurityMonitoringService, never()).recordPasswordResetSuppressed();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void requestPasswordReset_whenTransactionRollsBack_sendsNoMail() {
        UserEntity user = passwordUser(32L, "rollback@example.com");
        when(userRepository.findByEmailForWrite("rollback@example.com")).thenReturn(Optional.of(user));

        TransactionSynchronizationManager.initSynchronization();
        try {
            passwordResetService.requestPasswordReset(
                    new PasswordResetRequestDto("rollback@example.com", null));

            // 롤백 시에는 afterCommit 이 호출되지 않고 afterCompletion(ROLLED_BACK) 만 호출된다.
            for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
                synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            }

            verify(emailService, never()).sendPasswordResetEmail(any(), any(), any());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void requestPasswordReset_mailFailureInAfterCommit_doesNotPropagateAndIsRecorded() {
        UserEntity user = passwordUser(33L, "fail@example.com");
        when(userRepository.findByEmailForWrite("fail@example.com")).thenReturn(Optional.of(user));
        doThrow(new IllegalStateException("smtp down"))
                .when(emailService).sendPasswordResetEmail(any(), any(), any());

        TransactionSynchronizationManager.initSynchronization();
        try {
            passwordResetService.requestPasswordReset(
                    new PasswordResetRequestDto("fail@example.com", null));
            TransactionSynchronization synchronization = TransactionSynchronizationManager.getSynchronizations().get(0);

            assertThatCode(synchronization::afterCommit).doesNotThrowAnyException();

            verify(emailService).sendPasswordResetEmail(eq("fail@example.com"), any(), any());
            verify(authSecurityMonitoringService).recordPasswordResetSuppressed();
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void requestPasswordReset_mailFailureWithoutTransaction_doesNotPropagateAndIsRecorded() {
        UserEntity user = passwordUser(34L, "nofx@example.com");
        when(userRepository.findByEmailForWrite("nofx@example.com")).thenReturn(Optional.of(user));
        doThrow(new IllegalStateException("smtp down"))
                .when(emailService).sendPasswordResetEmail(any(), any(), any());

        assertThatCode(() -> passwordResetService.requestPasswordReset(
                new PasswordResetRequestDto("nofx@example.com", null)))
                .doesNotThrowAnyException();

        verify(authSecurityMonitoringService).recordPasswordResetSuppressed();
    }

    @Test
    void requestPasswordReset_dbFailureWithoutTransaction_doesNotThrowNoTransactionException() {
        UserEntity user = passwordUser(35L, "dbfail@example.com");
        when(userRepository.findByEmailForWrite("dbfail@example.com")).thenReturn(Optional.of(user));
        doThrow(new IllegalStateException("db down")).when(tokenRepository).deleteByUserId(35L);

        assertThatCode(() -> passwordResetService.requestPasswordReset(
                new PasswordResetRequestDto("dbfail@example.com", null)))
                .doesNotThrowAnyException();

        verify(authSecurityMonitoringService).recordPasswordResetSuppressed();
        verify(emailService, never()).sendPasswordResetEmail(any(), any(), any());
    }

    private UserEntity passwordUser(Long id, String email) {
        return UserEntity.builder()
                .id(id)
                .uniqueId(UUID.randomUUID())
                .email(email)
                .role("ROLE_USER")
                .name("user")
                .handle("@user" + id)
                .password("hashed-password")
                .build();
    }

    @Test
    void confirmPasswordReset_invalidatesExistingSessions() {
        UserEntity user = UserEntity.builder()
                .id(21L)
                .uniqueId(UUID.randomUUID())
                .email("user@example.com")
                .role("ROLE_USER")
                .name("user")
                .handle("@user")
                .password("old-password")
                .tokenVersion(4)
                .build();
        String rawToken = "reset-token";
        String tokenHash = sha256Hex(rawToken);
        PasswordResetToken resetToken = PasswordResetToken.builder()
                .token(tokenHash)
                .user(user)
                .expiryDate(LocalDateTime.now().plusMinutes(10))
                .used(false)
                .build();
        PasswordResetConfirmDto request = new PasswordResetConfirmDto(
                rawToken,
                "NewPassword1!",
                "NewPassword1!");

        when(tokenRepository.findByToken(tokenHash)).thenReturn(Optional.of(resetToken));
        when(userRepository.findByIdForWrite(21L)).thenReturn(Optional.of(user));
        when(tokenRepository.findByTokenForUpdate(tokenHash)).thenReturn(Optional.of(resetToken));
        when(passwordEncoder.encode("NewPassword1!")).thenReturn("encoded-password");

        passwordResetService.confirmPasswordReset(request);

        assertThat(resetToken.isUsed()).isTrue();
        assertThat(resetToken.getToken()).startsWith("used:");
        assertThat(resetToken.getToken()).doesNotContain(rawToken);
        assertThat(user.getTokenVersion()).isEqualTo(5);
        assertThat(user.getPassword()).isEqualTo("encoded-password");
        // 재설정 링크 완료 = 이메일 소유 확인 (Issue #48)
        assertThat(user.isEmailVerified()).isTrue();
        assertThat(user.getEmailVerifiedAt()).isNotNull();
        verify(userRepository).save(user);
        verify(refreshRepository).deleteByEmail("user@example.com");
        verify(tokenRepository).save(resetToken);
    }

    private String sha256Hex(String token) {
        try {
            byte[] hashed = MessageDigest.getInstance("SHA-256")
                    .digest(String.valueOf(token).getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
