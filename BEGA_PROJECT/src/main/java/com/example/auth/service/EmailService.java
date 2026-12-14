package com.example.auth.service;

import com.example.auth.util.FrontendRedirectUtil;
import com.example.auth.util.LogMaskingUtil;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.jobrunr.jobs.annotations.Job;
import com.example.auth.config.MailAsyncConfig;
import com.example.common.jobs.JobSubmissionGateway;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.core.task.TaskExecutor;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

@Slf4j
@Service
public class EmailService {

    private final JavaMailSender mailSender;
    private final JobSubmissionGateway jobScheduler;
    private final EmailJobTokenCipher emailJobTokenCipher;
    private final boolean mailEnabled;
    /** JobRunr 를 쓸 수 없을 때 인증 메일을 보내는 실행기. 호출 스레드(트랜잭션/DB 커넥션 보유)에서 SMTP 를 돌리지 않는다. */
    private final TaskExecutor mailFallbackExecutor;

    /** 단위 테스트용: 즉시 발송 폴백을 호출 스레드에서 동기 실행한다. */
    public EmailService(
            JavaMailSender mailSender,
            JobSubmissionGateway jobScheduler,
            EmailJobTokenCipher emailJobTokenCipher,
            boolean mailEnabled) {
        this(mailSender, jobScheduler, emailJobTokenCipher, mailEnabled, new SyncTaskExecutor());
    }

    public EmailService(
            JavaMailSender mailSender,
            JobSubmissionGateway jobScheduler,
            EmailJobTokenCipher emailJobTokenCipher,
            boolean mailEnabled,
            TaskExecutor mailFallbackExecutor) {
        this.mailSender = mailSender;
        this.jobScheduler = jobScheduler;
        this.emailJobTokenCipher = emailJobTokenCipher;
        this.mailEnabled = mailEnabled;
        this.mailFallbackExecutor = mailFallbackExecutor;
    }

    @Autowired
    public EmailService(
            JavaMailSender mailSender,
            JobSubmissionGateway jobScheduler,
            EmailJobTokenCipher emailJobTokenCipher,
            @Value("${app.mail.enabled:false}") boolean mailEnabled,
            @Qualifier(MailAsyncConfig.MAIL_FALLBACK_TASK_EXECUTOR) ObjectProvider<TaskExecutor> mailFallbackExecutor) {
        this(mailSender, jobScheduler, emailJobTokenCipher, mailEnabled,
                mailFallbackExecutor.getIfAvailable(EmailService::defaultMailFallbackExecutor));
    }

    private static TaskExecutor defaultMailFallbackExecutor() {
        SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("mail-fallback-");
        executor.setVirtualThreads(true);
        return executor;
    }

    @Value("${app.frontend.url:http://localhost:5176}")
    private String frontendUrl;

    public void sendOAuthEmailChallenge(String toEmail, String challengeId, String rawToken) {
        jobScheduler.requireWritable();
        if (!mailEnabled) {
            log.warn("Mail delivery disabled. OAuth email challenge cannot be delivered to {}",
                    LogMaskingUtil.maskEmail(toEmail));
            return;
        }
        // Do not enqueue this one-time bearer token: JobRunr persists method
        // arguments, which would create a second plaintext token store.
        sendOAuthEmailChallengeJob(toEmail, challengeId, rawToken);
    }

    @Job(name = "Send OAuth Email Challenge")
    public void sendOAuthEmailChallengeJob(String toEmail, String challengeId, String rawToken) {
        jobScheduler.requireWritable();
        if (!mailEnabled) {
            return;
        }
        String confirmationLink = UriComponentsBuilder.fromUriString(frontendUrl)
                .path("/oauth/email/confirm")
                .queryParam("challengeId", challengeId)
                .build()
                .encode()
                .toUriString() + "#token=" + UriUtils.encode(rawToken, StandardCharsets.UTF_8);
        SimpleMailMessage message = new SimpleMailMessage();
        message.setTo(toEmail);
        message.setSubject("[BEGA] 소셜 가입 이메일 확인");
        message.setText(
                "안녕하세요,\n\n"
                        + "소셜 계정의 이메일이 제공자에서 검증되지 않아 BEGA 이메일 확인이 필요합니다.\n\n"
                        + "아래 링크를 열어 가입을 완료해주세요:\n"
                        + confirmationLink + "\n\n"
                        + "이 링크는 30분 동안 한 번만 사용할 수 있습니다.\n"
                        + "본인이 요청하지 않았다면 이 이메일을 무시해주세요.\n");
        mailSender.send(message);
    }

    @PostConstruct
    void logMailMode() {
        if (mailEnabled) {
            log.info("Mail delivery is enabled.");
            return;
        }
        log.warn("Mail delivery is disabled by configuration. Email jobs will be skipped.");
    }

    public void sendPasswordResetEmail(String toEmail, String resetToken) {
        sendPasswordResetEmail(toEmail, resetToken, null);
    }

    public void sendPasswordResetEmail(String toEmail, String resetToken, String redirectPath) {
        jobScheduler.requireWritable();
        if (!mailEnabled) {
            log.debug("Mail delivery disabled. Skipping password reset email enqueue for {}", LogMaskingUtil.maskEmail(toEmail));
            return;
        }
        if (jobScheduler.isAvailable()) {
            try {
                String protectedResetToken = emailJobTokenCipher.encrypt(
                        EmailJobTokenCipher.Purpose.PASSWORD_RESET,
                        resetToken);
                jobScheduler.enqueue((EmailService emailService) ->
                        emailService.sendPasswordResetEmailJob(toEmail, protectedResetToken, redirectPath));
                log.info("Password reset email job enqueued for {}", LogMaskingUtil.maskEmail(toEmail));
                return;
            } catch (RuntimeException e) {
                log.warn("Failed to enqueue password reset email job for {}. Falling back to immediate send.", LogMaskingUtil.maskEmail(toEmail), e);
            }
        }

        log.warn("JobScheduler unavailable. Sending password reset email immediately for {}", LogMaskingUtil.maskEmail(toEmail));
        sendPasswordResetEmailJob(toEmail, resetToken, redirectPath);
    }

    /**
     * 실제 이메일 전송을 수행하는 백그라운드 작업
     * public이어야 JobRunr가 호출 가능
     */
    public void sendPasswordResetEmailJob(String toEmail, String resetToken) {
        sendPasswordResetEmailJob(toEmail, resetToken, null);
    }

    @Job(name = "Send Password Reset Email")
    public void sendPasswordResetEmailJob(String toEmail, String resetToken, String redirectPath) {
        jobScheduler.requireWritable();
        if (!mailEnabled) {
            log.debug("Mail delivery disabled. Skipping password reset email job for {}", LogMaskingUtil.maskEmail(toEmail));
            return;
        }
        String rawResetToken = emailJobTokenCipher.decrypt(
                EmailJobTokenCipher.Purpose.PASSWORD_RESET,
                resetToken);
        log.info("Starting email sending to {}", LogMaskingUtil.maskEmail(toEmail));
        String resetLink = UriComponentsBuilder.fromUriString(frontendUrl)
                .path("/password/reset/confirm")
                .queryParamIfPresent("redirect",
                        java.util.Optional.ofNullable(FrontendRedirectUtil.sanitizeRedirect(redirectPath)))
                .build()
                .encode()
                .toUriString() + "#token=" + UriUtils.encode(rawResetToken, StandardCharsets.UTF_8);

        SimpleMailMessage message = new SimpleMailMessage();
        message.setTo(toEmail);
        message.setSubject("[BEGA] 비밀번호 재설정 요청");
        message.setText(
                "안녕하세요,\n\n" +
                        "비밀번호 재설정을 요청하셨습니다.\n\n" +
                        "아래 링크를 클릭하여 비밀번호를 재설정해주세요:\n" +
                        resetLink + "\n\n" +
                        "이 링크는 15분 동안 유효합니다.\n\n" +
                        "본인이 요청하지 않았다면 이 이메일을 무시하셔도 됩니다.\n\n" +
                        "감사합니다.\n" +
                        "BEGA 팀");

        try {
            mailSender.send(message);
            log.info("Email sent successfully to {}", LogMaskingUtil.maskEmail(toEmail));
        } catch (Exception e) {
            log.error("Failed to send email to {}", LogMaskingUtil.maskEmail(toEmail), e);
            throw e; // 예외 발생 시 JobRunr가 재시도(Retry) 함
        }
    }

    /**
     * 이메일 회원가입 인증 메일을 보낸다. JobRunr 큐에는 원문 토큰 대신 암호화된 토큰만 남긴다.
     */
    public void sendSignupVerificationEmail(String toEmail, String rawToken, long ttlMinutes) {
        jobScheduler.requireWritable();
        if (!mailEnabled) {
            log.warn("Mail delivery disabled. Signup verification email cannot be delivered to {}",
                    LogMaskingUtil.maskEmail(toEmail));
            return;
        }
        if (jobScheduler.isAvailable()) {
            try {
                String protectedToken = emailJobTokenCipher.encrypt(
                        EmailJobTokenCipher.Purpose.EMAIL_VERIFICATION,
                        rawToken);
                jobScheduler.enqueue((EmailService emailService) ->
                        emailService.sendSignupVerificationEmailJob(toEmail, protectedToken, ttlMinutes));
                log.info("Signup verification email job enqueued for {}", LogMaskingUtil.maskEmail(toEmail));
                return;
            } catch (RuntimeException e) {
                log.warn("Failed to enqueue signup verification email job for {}. Falling back to immediate send.",
                        LogMaskingUtil.maskEmail(toEmail), e);
            }
        }
        // 즉시 발송 폴백은 별도 실행기에서 돌린다. 호출 스레드가 트랜잭션 안(또는 afterCommit 콜백 안)에서
        // DB 커넥션을 쥔 채 SMTP 응답을 기다리지 않게 하기 위함이다.
        try {
            mailFallbackExecutor.execute(() -> {
                try {
                    sendSignupVerificationEmailNow(toEmail, rawToken, ttlMinutes);
                } catch (RuntimeException e) {
                    log.warn("Fallback signup verification email failed for {}", LogMaskingUtil.maskEmail(toEmail), e);
                }
            });
        } catch (RuntimeException e) {
            log.error("Could not schedule fallback signup verification email for {}",
                    LogMaskingUtil.maskEmail(toEmail), e);
        }
    }

    @Job(name = "Send Signup Verification Email")
    public void sendSignupVerificationEmailJob(String toEmail, String protectedToken, long ttlMinutes) {
        jobScheduler.requireWritable();
        if (!mailEnabled) {
            log.debug("Mail delivery disabled. Skipping signup verification email job for {}",
                    LogMaskingUtil.maskEmail(toEmail));
            return;
        }
        String rawToken = emailJobTokenCipher.decrypt(
                EmailJobTokenCipher.Purpose.EMAIL_VERIFICATION,
                protectedToken);
        sendSignupVerificationEmailNow(toEmail, rawToken, ttlMinutes);
    }

    private void sendSignupVerificationEmailNow(String toEmail, String rawToken, long ttlMinutes) {
        // 토큰은 쿼리가 아니라 프래그먼트(#token=)로 싣는다. 프래그먼트는 브라우저가 서버로 보내지 않아
        // 서버/프록시 로그와 Referer 에 토큰이 남지 않는다. 비밀번호 재설정·계정 삭제 복구 링크와 같은 방식이다.
        String verificationLink = UriComponentsBuilder.fromUriString(frontendUrl)
                .path("/signup/verify-email")
                .build()
                .encode()
                .toUriString() + "#token=" + UriUtils.encode(rawToken, StandardCharsets.UTF_8);
        SimpleMailMessage message = new SimpleMailMessage();
        message.setTo(toEmail);
        message.setSubject("[BEGA] 회원가입 이메일 인증");
        message.setText(
                "안녕하세요,\n\n"
                        + "BEGA 회원가입을 완료하려면 아래 링크를 열어 이메일 주소를 인증해주세요:\n"
                        + verificationLink + "\n\n"
                        + "이 링크는 " + describeTtl(ttlMinutes) + " 동안 한 번만 사용할 수 있습니다.\n"
                        + "인증 전에는 로그인할 수 없습니다.\n\n"
                        + "본인이 가입하지 않았다면 이 이메일을 무시해주세요.\n\n"
                        + "감사합니다.\n"
                        + "BEGA 팀");
        try {
            mailSender.send(message);
            log.info("Signup verification email sent to {}", LogMaskingUtil.maskEmail(toEmail));
        } catch (Exception e) {
            log.error("Failed to send signup verification email to {}", LogMaskingUtil.maskEmail(toEmail), e);
            throw e;
        }
    }

    private static String describeTtl(long ttlMinutes) {
        if (ttlMinutes >= 60 && ttlMinutes % 60 == 0) {
            return (ttlMinutes / 60) + "시간";
        }
        return ttlMinutes + "분";
    }

    public void sendNewDeviceLoginEmail(String toEmail, String deviceLabel, String browser, String os, String ipAddress) {
        jobScheduler.requireWritable();
        if (!mailEnabled) {
            log.debug("Mail delivery disabled. Skipping new device login email enqueue for {}", LogMaskingUtil.maskEmail(toEmail));
            return;
        }
        if (jobScheduler.isAvailable()) {
            try {
                jobScheduler.enqueue((EmailService emailService) ->
                        emailService.sendNewDeviceLoginEmailJob(toEmail, deviceLabel, browser, os, ipAddress));
                log.info("New device login email job enqueued for {}", LogMaskingUtil.maskEmail(toEmail));
                return;
            } catch (RuntimeException e) {
                log.warn("Failed to enqueue new device login email job for {}. Falling back to immediate send.", LogMaskingUtil.maskEmail(toEmail), e);
            }
        }

        sendNewDeviceLoginEmailJob(toEmail, deviceLabel, browser, os, ipAddress);
    }

    @Job(name = "Send New Device Login Email")
    public void sendNewDeviceLoginEmailJob(String toEmail, String deviceLabel, String browser, String os, String ipAddress) {
        jobScheduler.requireWritable();
        if (!mailEnabled) {
            log.debug("Mail delivery disabled. Skipping new device login email job for {}", LogMaskingUtil.maskEmail(toEmail));
            return;
        }
        String detectedAt = LocalDateTime.now(ZoneId.of("Asia/Seoul"))
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        String accountSettingsLink = frontendUrl + "/mypage?view=accountSettings";

        SimpleMailMessage message = new SimpleMailMessage();
        message.setTo(toEmail);
        message.setSubject("[BEGA] 새 기기 로그인 안내");
        message.setText(
                "안녕하세요,\n\n" +
                        "회원님의 계정에서 새 기기 로그인이 확인되었습니다.\n\n" +
                        "감지 시각: " + detectedAt + " (KST)\n" +
                        "기기: " + deviceLabel + "\n" +
                        "브라우저: " + browser + "\n" +
                        "OS: " + os + "\n" +
                        "IP: " + ipAddress + "\n\n" +
                        "확인이 필요하면 아래 경로에서 최근 보안 활동과 기기 목록을 점검해주세요:\n" +
                        accountSettingsLink + "\n\n" +
                        "본인이 로그인한 경우에는 별도 조치가 필요하지 않습니다.\n" +
                        "본인이 아니라면 비밀번호를 변경하고 다른 기기 로그아웃을 진행해주세요.\n\n" +
                        "감사합니다.\n" +
                        "BEGA 팀");

        try {
            mailSender.send(message);
            log.info("New device login email sent to {}", LogMaskingUtil.maskEmail(toEmail));
        } catch (Exception e) {
            log.error("Failed to send new device login email to {}", LogMaskingUtil.maskEmail(toEmail), e);
            throw e;
        }
    }

    public void sendAccountDeletionRecoveryEmail(String toEmail, String recoveryToken, LocalDateTime scheduledFor) {
        sendAccountDeletionRecoveryEmail(toEmail, recoveryToken, scheduledFor, null);
    }

    public void sendAccountDeletionRecoveryEmail(String toEmail, String recoveryToken, LocalDateTime scheduledFor, String redirectPath) {
        jobScheduler.requireWritable();
        if (!mailEnabled) {
            log.debug("Mail delivery disabled. Skipping account deletion recovery email enqueue for {}", LogMaskingUtil.maskEmail(toEmail));
            return;
        }
        if (jobScheduler.isAvailable()) {
            try {
                String protectedRecoveryToken = emailJobTokenCipher.encrypt(
                        EmailJobTokenCipher.Purpose.ACCOUNT_DELETION_RECOVERY,
                        recoveryToken);
                jobScheduler.enqueue((EmailService emailService) ->
                        emailService.sendAccountDeletionRecoveryEmailJob(
                                toEmail,
                                protectedRecoveryToken,
                                scheduledFor,
                                redirectPath));
                log.info("Account deletion recovery email job enqueued for {}", LogMaskingUtil.maskEmail(toEmail));
                return;
            } catch (RuntimeException e) {
                log.warn("Failed to enqueue account deletion recovery email job for {}. Falling back to immediate send.", LogMaskingUtil.maskEmail(toEmail), e);
            }
        }

        sendAccountDeletionRecoveryEmailJob(toEmail, recoveryToken, scheduledFor, redirectPath);
    }

    public void sendAccountDeletionRecoveryEmailJob(String toEmail, String recoveryToken, LocalDateTime scheduledFor) {
        sendAccountDeletionRecoveryEmailJob(toEmail, recoveryToken, scheduledFor, null);
    }

    @Job(name = "Send Account Deletion Recovery Email")
    public void sendAccountDeletionRecoveryEmailJob(
            String toEmail,
            String recoveryToken,
            LocalDateTime scheduledFor,
            String redirectPath) {
        jobScheduler.requireWritable();
        if (!mailEnabled) {
            log.debug("Mail delivery disabled. Skipping account deletion recovery email job for {}", LogMaskingUtil.maskEmail(toEmail));
            return;
        }
        String rawRecoveryToken = emailJobTokenCipher.decrypt(
                EmailJobTokenCipher.Purpose.ACCOUNT_DELETION_RECOVERY,
                recoveryToken);
        String recoveryLink = UriComponentsBuilder.fromUriString(frontendUrl)
                .path("/account/deletion/recovery")
                .queryParamIfPresent("redirect",
                        java.util.Optional.ofNullable(FrontendRedirectUtil.sanitizeRedirect(redirectPath)))
                .build()
                .encode()
                .toUriString() + "#token=" + UriUtils.encode(rawRecoveryToken, StandardCharsets.UTF_8);
        String requestedAt = LocalDateTime.now(ZoneId.of("Asia/Seoul"))
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        String formattedSchedule = scheduledFor == null
                ? "예정된 삭제 시각 정보 없음"
                : scheduledFor.atZone(ZoneId.of("Asia/Seoul"))
                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));

        SimpleMailMessage message = new SimpleMailMessage();
        message.setTo(toEmail);
        message.setSubject("[BEGA] 탈퇴 예약 접수 및 복구 링크 안내");
        message.setText(
                "안녕하세요,\n\n" +
                        "계정 탈퇴 예약이 접수되었습니다.\n\n" +
                        "요청 시각: " + requestedAt + " (KST)\n" +
                        "최종 삭제 예정 시각: " + formattedSchedule + " (KST)\n\n" +
                        "유예 기간 동안에는 로그인할 수 없으며, 아래 링크에서 탈퇴 예약을 취소할 수 있습니다:\n" +
                        recoveryLink + "\n\n" +
                        "본인이 요청하지 않았다면 위 링크를 열어 즉시 복구해주세요.\n" +
                        "유예 기간이 지나면 데이터 정리 절차가 시작되어 복구가 어려울 수 있습니다.\n\n" +
                        "감사합니다.\n" +
                        "BEGA 팀");

        try {
            mailSender.send(message);
            log.info("Account deletion recovery email sent to {}", LogMaskingUtil.maskEmail(toEmail));
        } catch (Exception e) {
            log.error("Failed to send account deletion recovery email to {}", LogMaskingUtil.maskEmail(toEmail), e);
            throw e;
        }
    }
}
