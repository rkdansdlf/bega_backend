package com.example.auth.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
import java.util.Optional;
import java.util.UUID;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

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

        when(tokenRepository.findUserIdByToken(tokenHash)).thenReturn(Optional.of(21L));
        when(userRepository.findByIdForWrite(21L)).thenReturn(Optional.of(user));
        when(tokenRepository.findByTokenForUpdate(tokenHash)).thenReturn(Optional.of(resetToken));
        when(passwordEncoder.encode("NewPassword1!")).thenReturn("encoded-password");

        passwordResetService.confirmPasswordReset(request);

        assertThat(resetToken.isUsed()).isTrue();
        assertThat(resetToken.getToken()).startsWith("used:");
        assertThat(resetToken.getToken()).doesNotContain(rawToken);
        assertThat(user.getTokenVersion()).isEqualTo(5);
        assertThat(user.getPassword()).isEqualTo("encoded-password");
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
