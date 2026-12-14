package com.example.auth.service;

import com.example.auth.entity.RefreshToken;
import com.example.auth.repository.RefreshRepository;
import com.example.auth.repository.UserRepository;
import com.example.auth.util.JWTUtil;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthSessionService {

    private final RefreshRepository refreshRepository;
    private final JWTUtil jwtUtil;
    private final AuthSessionMetadataResolver authSessionMetadataResolver;
    private final RefreshTokenReuseDetector refreshTokenReuseDetector;
    private final RefreshTokenDigestService refreshTokenDigestService;
    private final UserRepository userRepository;

    public AuthSessionService(
            RefreshRepository refreshRepository,
            JWTUtil jwtUtil,
            AuthSessionMetadataResolver authSessionMetadataResolver,
            RefreshTokenReuseDetector refreshTokenReuseDetector,
            RefreshTokenDigestService refreshTokenDigestService) {
        this(
                refreshRepository,
                jwtUtil,
                authSessionMetadataResolver,
                refreshTokenReuseDetector,
                refreshTokenDigestService,
                null);
    }

    @Autowired
    public AuthSessionService(
            RefreshRepository refreshRepository,
            JWTUtil jwtUtil,
            AuthSessionMetadataResolver authSessionMetadataResolver,
            RefreshTokenReuseDetector refreshTokenReuseDetector,
            RefreshTokenDigestService refreshTokenDigestService,
            UserRepository userRepository) {
        this.refreshRepository = refreshRepository;
        this.jwtUtil = jwtUtil;
        this.authSessionMetadataResolver = authSessionMetadataResolver;
        this.refreshTokenReuseDetector = refreshTokenReuseDetector;
        this.refreshTokenDigestService = refreshTokenDigestService;
        this.userRepository = userRepository;
    }

    public record PreparedRefreshSession(
            String sessionId,
            RefreshToken matchedToken,
            AuthSessionMetadataResolver.SessionMetadata metadata) {
    }

    public record IssuedRefreshSession(String token, String sessionId) {
    }

    @Transactional(readOnly = true)
    public PreparedRefreshSession prepareRefreshSession(String email, HttpServletRequest request) {
        AuthSessionMetadataResolver.SessionMetadata metadata = authSessionMetadataResolver.resolve(request);
        String currentRefreshToken = extractRefreshToken(request);
        RefreshToken matchedToken = findCurrentRefreshToken(email, currentRefreshToken);
        if (matchedToken == null) {
            matchedToken = findRefreshTokenBySessionId(email, currentRefreshToken);
        }
        if (matchedToken == null) {
            matchedToken = findActiveRefreshTokenBySessionContext(email, metadata);
        }

        String sessionId = normalizeSessionId(matchedToken != null ? matchedToken.getSessionId() : null);
        if (sessionId == null) {
            sessionId = UUID.randomUUID().toString();
        }

        return new PreparedRefreshSession(sessionId, matchedToken, metadata);
    }

    @Transactional
    public IssuedRefreshSession issueRefreshSession(
            String email,
            String role,
            Long userId,
            Integer tokenVersion,
            HttpServletRequest request) {
        if (userRepository != null) {
            if (userId != null) {
                userRepository.findByIdForWrite(userId);
            } else if (email != null && !email.isBlank()) {
                userRepository.findByEmailForWrite(email);
            }
        }
        PreparedRefreshSession prepared = prepareRefreshSession(email, request);
        String refreshToken = jwtUtil.createRefreshToken(email, role, userId, tokenVersion, prepared.sessionId());
        persistRefreshToken(email, prepared.sessionId(), refreshToken, prepared.matchedToken(), prepared.metadata());
        return new IssuedRefreshSession(refreshToken, prepared.sessionId());
    }

    @Transactional
    public String issueRefreshToken(
            String email,
            String role,
            Long userId,
            Integer tokenVersion,
            HttpServletRequest request) {
        return issueRefreshSession(email, role, userId, tokenVersion, request).token();
    }

    @Transactional
    public IssuedRefreshSession rotateRefreshSession(
            RefreshToken existingToken,
            String email,
            String role,
            Long userId,
            Integer tokenVersion,
            HttpServletRequest request,
            String requestedSessionId) {
        AuthSessionMetadataResolver.SessionMetadata metadata = authSessionMetadataResolver.resolve(request);
        String sessionId = normalizeSessionId(requestedSessionId);
        if (sessionId == null && existingToken != null) {
            sessionId = normalizeSessionId(existingToken.getSessionId());
        }
        if (sessionId == null) {
            sessionId = UUID.randomUUID().toString();
        }

        // [Security Fix - Medium #4] 회전 전 원본 token을 재사용 탐지 마커로 등록.
        String previousTokenValue = extractRefreshToken(request);
        if (previousTokenValue != null && !previousTokenValue.isBlank() && userId != null) {
            long mappingTtlMillis = jwtUtil.getRefreshTokenExpirationTime();
            Date previousTokenExpiration = jwtUtil.getExpiration(previousTokenValue);
            if (previousTokenExpiration != null) {
                mappingTtlMillis = Math.min(
                        mappingTtlMillis,
                        previousTokenExpiration.getTime() - System.currentTimeMillis());
            }
            refreshTokenReuseDetector.markRotated(
                    previousTokenValue,
                    userId,
                    sessionId,
                    mappingTtlMillis);
        }

        String refreshToken = jwtUtil.createRefreshToken(email, role, userId, tokenVersion, sessionId);
        persistRefreshToken(email, sessionId, refreshToken, existingToken, metadata);
        return new IssuedRefreshSession(refreshToken, sessionId);
    }

    @Transactional
    public String rotateRefreshToken(
            RefreshToken existingToken,
            String email,
            String role,
            Long userId,
            Integer tokenVersion,
            HttpServletRequest request) {
        String requestedSessionId = existingToken == null ? null : existingToken.getSessionId();
        return rotateRefreshSession(
                existingToken,
                email,
                role,
                userId,
                tokenVersion,
                request,
                requestedSessionId).token();
    }

    @Transactional
    public void deleteRefreshTokenByEmail(String email) {
        if (email == null || email.isBlank()) {
            return;
        }
        refreshRepository.deleteByEmail(email);
    }

    @Transactional
    public void deleteRefreshToken(RefreshToken refreshToken) {
        if (refreshToken == null) {
            return;
        }
        refreshRepository.delete(refreshToken);
    }

    @Transactional
    public void deleteRefreshTokens(Iterable<RefreshToken> refreshTokens) {
        if (refreshTokens == null) {
            return;
        }
        refreshRepository.deleteAll(refreshTokens);
    }

    @Transactional(readOnly = true)
    public List<RefreshToken> findRefreshTokensByEmail(String email) {
        if (email == null || email.isBlank()) {
            return List.of();
        }
        return findActiveRefreshTokensByEmail(email);
    }

    @Transactional(readOnly = true)
    public List<RefreshToken> findActiveRefreshTokensByEmail(String email) {
        if (email == null || email.isBlank()) {
            return List.of();
        }
        return refreshRepository.findActiveByEmailOrderByIdDesc(email, LocalDateTime.now());
    }

    @Transactional(readOnly = true)
    public RefreshToken findActiveRefreshTokenBySessionIdentifier(String email, String sessionIdentifier) {
        if (email == null || email.isBlank() || sessionIdentifier == null || sessionIdentifier.isBlank()) {
            return null;
        }

        LocalDateTime now = LocalDateTime.now();
        RefreshToken matchingSession = firstToken(refreshRepository.findActiveByEmailAndSessionIdOrderByIdDesc(
                email,
                sessionIdentifier,
                now,
                PageRequest.of(0, 1)));

        RefreshToken matchingLegacyToken;
        try {
            long legacyTokenId = Long.parseLong(sessionIdentifier);
            matchingLegacyToken = refreshRepository.findById(legacyTokenId)
                    .filter(token -> token.getEmail() != null && email.equalsIgnoreCase(token.getEmail()))
                    .filter(token -> token.getSessionId() == null || token.getSessionId().isBlank())
                    .filter(token -> !isRefreshTokenExpired(token))
                    .orElse(null);
        } catch (NumberFormatException exception) {
            return matchingSession;
        }

        if (matchingSession == null) {
            return matchingLegacyToken;
        }
        if (matchingLegacyToken == null) {
            return matchingSession;
        }
        return matchingSession.getId() >= matchingLegacyToken.getId() ? matchingSession : matchingLegacyToken;
    }

    @Transactional(readOnly = true)
    public RefreshToken resolveCurrentActiveSessionToken(String email, HttpServletRequest request) {
        if (email == null || email.isBlank()) {
            return null;
        }

        String currentRefreshToken = extractRefreshToken(request);
        if (currentRefreshToken != null && !currentRefreshToken.isBlank()) {
            LocalDateTime now = LocalDateTime.now();
            String requestedSessionId = safelyExtractSessionId(currentRefreshToken);
            if (requestedSessionId != null) {
                RefreshToken sessionIdMatchedToken = firstToken(
                        refreshRepository.findActiveByEmailAndSessionIdOrderByIdDesc(
                                email,
                                requestedSessionId,
                                now,
                                PageRequest.of(0, 1)));
                if (sessionIdMatchedToken != null) {
                    return sessionIdMatchedToken;
                }
            }

            RefreshToken digestMatchedToken = refreshRepository.findByTokenDigest(
                    refreshTokenDigestService.digest(currentRefreshToken));
            if (digestMatchedToken != null
                    && digestMatchedToken.getEmail() != null
                    && email.equalsIgnoreCase(digestMatchedToken.getEmail())
                    && !isRefreshTokenExpired(digestMatchedToken)) {
                return digestMatchedToken;
            }
        }

        AuthSessionMetadataResolver.SessionMetadata metadata = authSessionMetadataResolver.resolve(request);
        return firstToken(refreshRepository.findTopActiveByEmailAndSessionContextOrderByIdDesc(
                email,
                metadata.deviceType(),
                metadata.deviceLabel(),
                metadata.browser(),
                metadata.os(),
                metadata.ip(),
                metadata.now(),
                PageRequest.of(0, 1)));
    }

    @Transactional
    public int deleteRefreshSession(String email, RefreshToken refreshToken) {
        if (email == null || email.isBlank() || refreshToken == null) {
            return 0;
        }

        String sessionId = normalizeSessionId(refreshToken.getSessionId());
        if (sessionId != null) {
            return refreshRepository.deleteByEmailAndSessionId(email, sessionId);
        }

        refreshRepository.delete(refreshToken);
        return 1;
    }

    @Transactional
    public int deleteOtherActiveRefreshSessions(String email, RefreshToken currentSessionToken) {
        if (email == null || email.isBlank() || currentSessionToken == null) {
            return 0;
        }

        LocalDateTime now = LocalDateTime.now();
        String currentSessionId = normalizeSessionId(currentSessionToken.getSessionId());
        if (currentSessionId != null) {
            return refreshRepository.deleteActiveByEmailAndSessionIdNot(email, currentSessionId, now);
        }
        if (currentSessionToken.getId() == null) {
            return 0;
        }
        return refreshRepository.deleteActiveByEmailAndIdNot(email, currentSessionToken.getId(), now);
    }

    private RefreshToken findCurrentRefreshToken(String email, String currentRefreshToken) {
        if (email == null || email.isBlank() || currentRefreshToken == null || currentRefreshToken.isBlank()) {
            return null;
        }
        String tokenDigest = refreshTokenDigestService.digest(currentRefreshToken);
        return refreshRepository.findAllByTokenDigest(tokenDigest).stream()
                .filter(token -> token.getEmail() != null)
                .filter(token -> email.equalsIgnoreCase(token.getEmail()))
                .findFirst()
                .orElse(null);
    }

    private RefreshToken findRefreshTokenBySessionId(String email, String currentRefreshToken) {
        if (email == null || email.isBlank() || currentRefreshToken == null || currentRefreshToken.isBlank()) {
            return null;
        }

        String sessionId = safelyExtractSessionId(currentRefreshToken);
        if (sessionId == null) {
            return null;
        }

        return firstToken(refreshRepository.findAllByEmailAndSessionId(email, sessionId));
    }

    private RefreshToken findActiveRefreshTokenBySessionContext(
            String email,
            AuthSessionMetadataResolver.SessionMetadata metadata) {
        if (email == null || email.isBlank() || metadata == null) {
            return null;
        }

        return firstToken(refreshRepository.findActiveByEmailAndSessionContextOrderByLastSeenDesc(
                email,
                metadata.deviceType(),
                metadata.deviceLabel(),
                metadata.browser(),
                metadata.os(),
                metadata.ip(),
                metadata.now()));
    }

    @Transactional(readOnly = true)
    public RefreshToken resolveCurrentSessionToken(List<RefreshToken> refreshTokens, HttpServletRequest request) {
        if (refreshTokens == null || refreshTokens.isEmpty()) {
            return null;
        }

        String currentRefreshToken = extractRefreshToken(request);
        if (currentRefreshToken != null) {
            String requestedSessionId = safelyExtractSessionId(currentRefreshToken);
            if (requestedSessionId != null) {
                RefreshToken sessionIdMatchedToken = refreshTokens.stream()
                        .filter(token -> !isRefreshTokenExpired(token))
                        .filter(token -> requestedSessionId.equals(normalizeSessionId(token.getSessionId())))
                        .findFirst()
                        .orElse(null);
                if (sessionIdMatchedToken != null) {
                    return sessionIdMatchedToken;
                }
            }

            String tokenDigest = refreshTokenDigestService.digest(currentRefreshToken);
            RefreshToken cookieMatchedToken = refreshTokens.stream()
                    .filter(token -> token.getTokenDigest() != null)
                    .filter(token -> tokenDigest.equals(token.getTokenDigest()))
                    .filter(token -> !isRefreshTokenExpired(token))
                    .findFirst()
                    .orElse(null);
            if (cookieMatchedToken != null) {
                return cookieMatchedToken;
            }
        }

        AuthSessionMetadataResolver.SessionMetadata metadata = authSessionMetadataResolver.resolve(request);
        return refreshTokens.stream()
                .filter(token -> !isRefreshTokenExpired(token))
                .filter(token -> isSameSessionContext(token, metadata))
                .findFirst()
                .orElse(null);
    }

    public AuthSessionMetadataResolver.SessionMetadata resolveRequestMetadata(HttpServletRequest request) {
        return authSessionMetadataResolver.resolve(request);
    }

    public String normalizeText(String value, String fallback) {
        return normalizeTextValue(value, fallback);
    }

    public String extractCookieValue(HttpServletRequest request, String cookieName) {
        if (!"Refresh".equals(cookieName)) {
            if (request == null) {
                return null;
            }
            Cookie[] cookies = request.getCookies();
            if (cookies == null) {
                return null;
            }
            for (Cookie cookie : cookies) {
                if (cookieName != null && cookieName.equals(cookie.getName())) {
                    return cookie.getValue();
                }
            }
            return null;
        }
        return extractRefreshToken(request);
    }

    public String extractRefreshToken(HttpServletRequest request) {
        if (request == null) {
            return null;
        }

        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }

        for (Cookie cookie : cookies) {
            if ("Refresh".equals(cookie.getName())) {
                return cookie.getValue();
            }
        }

        return null;
    }

    public boolean isRefreshTokenExpired(RefreshToken refreshToken) {
        return refreshToken == null
                || refreshToken.getExpiryDate() == null
                || refreshToken.getExpiryDate().isBefore(LocalDateTime.now());
    }

    public String resolveSessionIdentifier(RefreshToken refreshToken) {
        if (refreshToken == null) {
            return null;
        }

        String sessionId = normalizeSessionId(refreshToken.getSessionId());
        if (sessionId != null) {
            return sessionId;
        }
        if (refreshToken.getId() != null) {
            return String.valueOf(refreshToken.getId());
        }
        return String.valueOf(Math.abs(Objects.hash(refreshToken.getEmail(), refreshToken.getTokenDigest())));
    }

    private RefreshToken persistRefreshToken(
            String email,
            String sessionId,
            String token,
            RefreshToken existingToken,
            AuthSessionMetadataResolver.SessionMetadata metadata) {
        RefreshToken target = existingToken != null ? existingToken : new RefreshToken();
        target.setEmail(email);
        target.setSessionId(sessionId);
        target.setTokenDigest(refreshTokenDigestService.digest(token));
        target.setExpiryDate(metadata.now().plusSeconds(Math.max(1L, jwtUtil.getRefreshTokenExpirationTime() / 1000)));
        target.setDeviceType(metadata.deviceType());
        target.setDeviceLabel(metadata.deviceLabel());
        target.setBrowser(metadata.browser());
        target.setOs(metadata.os());
        target.setIp(metadata.ip());
        target.setLastSeenAt(metadata.now());
        RefreshToken savedToken = refreshRepository.save(target);
        deleteDuplicateSessionContextTokens(savedToken);
        return savedToken;
    }

    private void deleteDuplicateSessionContextTokens(RefreshToken selectedToken) {
        if (selectedToken == null
                || selectedToken.getId() == null
                || selectedToken.getEmail() == null
                || selectedToken.getEmail().isBlank()) {
            return;
        }

        List<RefreshToken> duplicateTokens = refreshRepository.findDuplicateSessionContexts(
                selectedToken.getEmail(),
                normalizeTextValue(selectedToken.getDeviceType(), "desktop"),
                normalizeTextValue(selectedToken.getDeviceLabel(), "알 수 없는 기기"),
                normalizeTextValue(selectedToken.getBrowser(), "Unknown"),
                normalizeTextValue(selectedToken.getOs(), "Unknown"),
                normalizeTextValue(selectedToken.getIp(), "unknown"),
                selectedToken.getId());
        if (duplicateTokens != null && !duplicateTokens.isEmpty()) {
            refreshRepository.deleteAll(duplicateTokens);
        }
    }

    private boolean isSameSessionContext(
            RefreshToken token,
            AuthSessionMetadataResolver.SessionMetadata metadata) {
        if (token == null || metadata == null) {
            return false;
        }

        if (!normalizeTextValue(token.getDeviceType(), "desktop")
                .equals(metadata.deviceType())) {
            return false;
        }
        if (!normalizeTextValue(token.getDeviceLabel(), "알 수 없는 기기")
                .equals(metadata.deviceLabel())) {
            return false;
        }
        if (!normalizeTextValue(token.getBrowser(), "Unknown")
                .equals(metadata.browser())) {
            return false;
        }
        if (!normalizeTextValue(token.getOs(), "Unknown")
                .equals(metadata.os())) {
            return false;
        }

        String tokenIp = normalizeTextValue(token.getIp(), "unknown");
        if (metadata.ip() == null || metadata.ip().isBlank()) {
            return "unknown".equals(tokenIp);
        }
        return tokenIp.equals(metadata.ip());
    }

    private RefreshToken firstToken(List<RefreshToken> refreshTokens) {
        if (refreshTokens == null || refreshTokens.isEmpty()) {
            return null;
        }
        return refreshTokens.get(0);
    }

    private String normalizeTextValue(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return value.trim();
    }

    private String safelyExtractSessionId(String refreshToken) {
        try {
            return normalizeSessionId(jwtUtil.getSessionId(refreshToken));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private String normalizeSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        String normalized = sessionId.trim();
        for (int i = 0; i < normalized.length(); i++) {
            if (Character.isISOControl(normalized.charAt(i))) {
                return null;
            }
        }
        return normalized;
    }
}
