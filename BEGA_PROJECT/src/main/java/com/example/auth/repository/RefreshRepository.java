package com.example.auth.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Pageable;

import com.example.auth.entity.RefreshToken;

import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.List;

public interface RefreshRepository extends JpaRepository<RefreshToken, Long> {

    RefreshToken findByEmail(String email);

    @Query("select r from RefreshToken r where r.tokenDigest = :tokenDigest")
    RefreshToken findByTokenDigest(@Param("tokenDigest") String tokenDigest);

    List<RefreshToken> findAllByEmailOrderByIdDesc(String email);

    @Query("""
            select r
              from RefreshToken r
             where r.email = :email
               and r.expiryDate >= :now
             order by r.id desc
            """)
    List<RefreshToken> findActiveByEmailOrderByIdDesc(
            @Param("email") String email,
            @Param("now") LocalDateTime now);

    @Query("""
            select r
              from RefreshToken r
             where lower(r.email) = lower(:email)
               and r.sessionId = :sessionId
               and r.expiryDate >= :now
             order by r.id desc
            """)
    List<RefreshToken> findActiveByEmailAndSessionIdOrderByIdDesc(
            @Param("email") String email,
            @Param("sessionId") String sessionId,
            @Param("now") LocalDateTime now,
            Pageable pageable);

    @Query("""
            select r.id
              from RefreshToken r
             where r.expiryDate is null or r.expiryDate < :cutoff
             order by r.id
            """)
    List<Long> findExpiredTokenIds(
            @Param("cutoff") LocalDateTime cutoff,
            Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            delete from RefreshToken r
             where r.id in :ids
               and (r.expiryDate is null or r.expiryDate < :cutoff)
            """)
    int deleteExpiredByIds(
            @Param("ids") List<Long> ids,
            @Param("cutoff") LocalDateTime cutoff);

    List<RefreshToken> findAllByEmail(String email);

    List<RefreshToken> findAllByEmailAndTokenDigestNot(String email, String tokenDigest);

    @Query("select r from RefreshToken r where r.tokenDigest = :tokenDigest")
    List<RefreshToken> findAllByTokenDigest(@Param("tokenDigest") String tokenDigest);

    @Query("""
            select r
              from RefreshToken r
             where lower(r.email) = lower(:email)
               and r.sessionId = :sessionId
             order by r.id desc
            """)
    List<RefreshToken> findAllByEmailAndSessionId(
            @Param("email") String email,
            @Param("sessionId") String sessionId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            delete from RefreshToken r
             where lower(r.email) = lower(:email)
               and r.sessionId = :sessionId
            """)
    int deleteByEmailAndSessionId(
            @Param("email") String email,
            @Param("sessionId") String sessionId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            delete from RefreshToken r
             where lower(r.email) = lower(:email)
               and r.expiryDate >= :now
               and (r.sessionId is null or r.sessionId <> :sessionId)
            """)
    int deleteActiveByEmailAndSessionIdNot(
            @Param("email") String email,
            @Param("sessionId") String sessionId,
            @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            delete from RefreshToken r
             where lower(r.email) = lower(:email)
               and r.expiryDate >= :now
               and r.id <> :currentTokenId
            """)
    int deleteActiveByEmailAndIdNot(
            @Param("email") String email,
            @Param("currentTokenId") Long currentTokenId,
            @Param("now") LocalDateTime now);

    @Query("""
            select r
              from RefreshToken r
             where lower(r.email) = lower(:email)
               and r.deviceType = :deviceType
               and r.deviceLabel = :deviceLabel
               and r.browser = :browser
               and r.os = :os
               and r.ip = :ip
               and r.expiryDate >= :now
             order by r.lastSeenAt desc, r.id desc
            """)
    List<RefreshToken> findActiveByEmailAndSessionContextOrderByLastSeenDesc(
            @Param("email") String email,
            @Param("deviceType") String deviceType,
            @Param("deviceLabel") String deviceLabel,
            @Param("browser") String browser,
            @Param("os") String os,
            @Param("ip") String ip,
            @Param("now") LocalDateTime now);

    @Query("""
            select r
              from RefreshToken r
             where lower(r.email) = lower(:email)
               and r.deviceType = :deviceType
               and r.deviceLabel = :deviceLabel
               and r.browser = :browser
               and r.os = :os
               and r.ip = :ip
               and r.expiryDate >= :now
             order by r.id desc
            """)
    List<RefreshToken> findTopActiveByEmailAndSessionContextOrderByIdDesc(
            @Param("email") String email,
            @Param("deviceType") String deviceType,
            @Param("deviceLabel") String deviceLabel,
            @Param("browser") String browser,
            @Param("os") String os,
            @Param("ip") String ip,
            @Param("now") LocalDateTime now,
            Pageable pageable);

    @Query("""
            select r
              from RefreshToken r
             where lower(r.email) = lower(:email)
               and r.deviceType = :deviceType
               and r.deviceLabel = :deviceLabel
               and r.browser = :browser
               and r.os = :os
               and r.ip = :ip
               and r.id <> :selectedId
             order by r.lastSeenAt desc, r.id desc
            """)
    List<RefreshToken> findDuplicateSessionContexts(
            @Param("email") String email,
            @Param("deviceType") String deviceType,
            @Param("deviceLabel") String deviceLabel,
            @Param("browser") String browser,
            @Param("os") String os,
            @Param("ip") String ip,
            @Param("selectedId") Long selectedId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from RefreshToken r where r.tokenDigest = :tokenDigest")
    List<RefreshToken> findAllByTokenDigestForUpdate(@Param("tokenDigest") String tokenDigest);

    int deleteByEmail(String email);
}
