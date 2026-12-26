package com.example.auth.repository;

import com.example.auth.entity.UserEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface UserRepository extends JpaRepository<UserEntity, Long> {

    @Query(value = "SELECT COUNT(*) FROM users WHERE profile_image_url LIKE '%' || :substring || '%' ESCAPE '!' "
            + "OR profile_feed_image_url LIKE '%' || :substring || '%' ESCAPE '!'", nativeQuery = true)
    long countPossibleProfileImageReferences(@Param("substring") String substring);

    boolean existsByIdAndPendingDeletionTrue(Long id);

    boolean existsByIdAndPendingDeletionTrueAndDeletionScheduledForIsNotNull(Long id);

  Optional<UserEntity> findByHandle(String handle);

  @org.springframework.data.jpa.repository.EntityGraph(attributePaths = { "favoriteTeam" })
  @Query("SELECT u FROM UserEntity u WHERE u.handle = :handle")
  Optional<UserEntity> findByHandleWithFavoriteTeam(@Param("handle") String handle);

  @org.springframework.data.jpa.repository.EntityGraph(attributePaths = { "favoriteTeam" })
  @Query("SELECT u FROM UserEntity u WHERE u.id = :id")
  Optional<UserEntity> findByIdWithFavoriteTeam(@Param("id") Long id);

  Boolean existsByHandle(String handle);

  Optional<UserEntity> findByUniqueId(java.util.UUID uniqueId);

  Optional<UserEntity> findByName(String name);

  Boolean existsByEmail(String email);

  Optional<UserEntity> findByEmail(String email);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT u FROM UserEntity u WHERE u.email = :email")
  Optional<UserEntity> findByEmailForWrite(@Param("email") String email);

  default boolean existsFinalizedTombstoneById(Long userId) {
    if (userId == null) {
      return false;
    }
    return findById(userId).filter(user -> {
      String email = user.getEmail();
      String base = "deleted-" + userId;
      return !user.isEnabled()
          && user.isPendingDeletion()
          && user.getDeletionScheduledFor() == null
          && user.isLocked()
          && "탈퇴한 사용자".equals(user.getName())
          && user.getPassword() == null
          && user.getProvider() == null
          && user.getProviderId() == null
          && email != null
          && email.endsWith("@deleted.invalid")
          && (email.equals(base + "@deleted.invalid") || email.startsWith(base + "-"));
    }).isPresent();
  }

  interface LoginPasswordProjection {
    Long getId();

    String getPassword();
  }

  @Query("""
      SELECT
        u.id AS id,
        u.password AS password
      FROM UserEntity u
      WHERE u.email = :email
      """)
  Optional<LoginPasswordProjection> findLoginPasswordByEmail(@Param("email") String email);

  @org.springframework.data.jpa.repository.EntityGraph(attributePaths = { "providers" })
  Optional<UserEntity> findWithProvidersByEmail(String email);

  List<UserEntity> findByEmailContainingOrNameContaining(String email, String name);

  List<UserEntity> findByEmailContainingOrNameContainingOrderByIdAsc(String email, String name);

  Optional<UserEntity> findByNameIgnoreCase(String name);

  List<UserEntity> findAllByOrderByIdAsc();

  @org.springframework.data.jpa.repository.Query("SELECT u.profileImageUrl FROM UserEntity u WHERE u.id = :userId")
  Optional<String> findProfileImageUrlById(@org.springframework.data.repository.query.Param("userId") Long userId);

  @org.springframework.data.jpa.repository.Query("SELECT u.profileFeedImageUrl FROM UserEntity u WHERE u.id = :userId")
  Optional<String> findProfileFeedImageUrlById(@org.springframework.data.repository.query.Param("userId") Long userId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT u FROM UserEntity u WHERE u.id = :userId")
  Optional<UserEntity> findByIdForWrite(@org.springframework.data.repository.query.Param("userId") Long userId);

  @Modifying
  @Query("UPDATE UserEntity u SET u.pendingDeletion = false, u.deletionRequestedAt = null, "
      + "u.deletionScheduledFor = null, u.enabled = true, u.tokenVersion = coalesce(u.tokenVersion, 0) + 1 "
      + "WHERE u.id = :userId AND u.pendingDeletion = true AND u.deletionScheduledFor IS NOT NULL "
      + "AND u.deletionScheduledFor > :now")
  int restoreAccountIfPending(
      @Param("userId") Long userId,
      @Param("now") java.time.LocalDateTime now);

  @Modifying
  @Query("UPDATE UserEntity u SET u.cheerPoints = u.cheerPoints - 1 WHERE u.id = :userId AND u.cheerPoints >= 1")
  int deductOneCheerPointIfAvailable(@Param("userId") Long userId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @org.springframework.data.jpa.repository.QueryHints(
      @jakarta.persistence.QueryHint(name = "jakarta.persistence.lock.timeout", value = "1000"))
  @Query("SELECT u FROM UserEntity u WHERE u.id = :userId")
  Optional<UserEntity> lockPaymentConfirmationOwnerForWrite(
      @org.springframework.data.repository.query.Param("userId") Long userId);

  @Query("""
      SELECT CASE WHEN COUNT(u) > 0 THEN true ELSE false END
      FROM UserEntity u
      WHERE u.id = :userId
        AND u.enabled = true
        AND (
          u.locked = false
          OR (
            u.lockExpiresAt IS NOT NULL
            AND u.lockExpiresAt < CURRENT_TIMESTAMP
          )
        )
      """)
  boolean existsUsableAuthorById(@Param("userId") Long userId);

  @Query("""
      SELECT CASE WHEN COUNT(u) > 0 THEN true ELSE false END
      FROM UserEntity u
      WHERE u.id = :userId
        AND COALESCE(u.tokenVersion, 0) = :tokenVersion
        AND u.enabled = true
        AND (
          u.locked = false
          OR (
            u.lockExpiresAt IS NOT NULL
            AND u.lockExpiresAt < CURRENT_TIMESTAMP
          )
        )
      """)
  boolean existsUsableAuthorByIdAndTokenVersion(@Param("userId") Long userId,
      @Param("tokenVersion") int tokenVersion);

  @Query("""
      SELECT u.role
      FROM UserEntity u
      WHERE u.id = :userId
        AND COALESCE(u.tokenVersion, 0) = COALESCE(:tokenVersion, 0)
        AND u.enabled = true
        AND (
          u.locked = false
          OR (
            u.lockExpiresAt IS NOT NULL
            AND u.lockExpiresAt < CURRENT_TIMESTAMP
          )
        )
      """)
  Optional<String> findUsableRoleByIdAndTokenVersion(@Param("userId") Long userId,
      @Param("tokenVersion") Integer tokenVersion);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("""
      SELECT u.id
      FROM UserEntity u
      WHERE u.id = :userId
        AND u.enabled = true
        AND (
          u.locked = false
          OR (
            u.lockExpiresAt IS NOT NULL
            AND u.lockExpiresAt < CURRENT_TIMESTAMP
          )
        )
      """)
  java.util.Optional<Long> lockUsableAuthorForWrite(@Param("userId") Long userId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("""
      SELECT u.id
      FROM UserEntity u
      WHERE u.id = :userId
        AND COALESCE(u.tokenVersion, 0) = :tokenVersion
        AND u.enabled = true
        AND (
          u.locked = false
          OR (
            u.lockExpiresAt IS NOT NULL
            AND u.lockExpiresAt < CURRENT_TIMESTAMP
          )
        )
      """)
  java.util.Optional<Long> lockUsableAuthorForWriteWithTokenVersion(@Param("userId") Long userId,
      @Param("tokenVersion") int tokenVersion);

  @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
  @Transactional
  @org.springframework.data.jpa.repository.Query("UPDATE UserEntity u SET u.profileImageUrl = :profilePath WHERE u.id = :userId")
  int updateProfileImageUrlById(@org.springframework.data.repository.query.Param("userId") Long userId,
      @org.springframework.data.repository.query.Param("profilePath") String profilePath);

  @org.springframework.data.jpa.repository.Modifying(clearAutomatically = true, flushAutomatically = true)
  @Transactional
  @org.springframework.data.jpa.repository.Query("UPDATE UserEntity u SET u.profileImageUrl = :profilePath, u.profileFeedImageUrl = :profileFeedImagePath WHERE u.id = :userId")
  int updateProfileImageUrlsById(@org.springframework.data.repository.query.Param("userId") Long userId,
      @org.springframework.data.repository.query.Param("profilePath") String profilePath,
      @org.springframework.data.repository.query.Param("profileFeedImagePath") String profileFeedImagePath);

  @org.springframework.data.jpa.repository.Modifying(clearAutomatically = true, flushAutomatically = true)
  @Transactional
  @org.springframework.data.jpa.repository.Query("UPDATE UserEntity u SET u.createdAt = :createdAt WHERE u.id = :userId")
  int anonymizeCreatedAtById(@org.springframework.data.repository.query.Param("userId") Long userId,
      @org.springframework.data.repository.query.Param("createdAt") java.time.LocalDateTime createdAt);

  @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
  @Transactional
  @org.springframework.data.jpa.repository.Query("""
      UPDATE UserEntity u
      SET u.lastLoginDate = :lastLoginDate,
          u.cheerPoints = :cheerPoints
      WHERE u.id = :userId
      """)
  int updateLoginActivity(@org.springframework.data.repository.query.Param("userId") Long userId,
      @org.springframework.data.repository.query.Param("lastLoginDate") java.time.LocalDateTime lastLoginDate,
      @org.springframework.data.repository.query.Param("cheerPoints") int cheerPoints);

  @org.springframework.data.jpa.repository.Modifying
  @Transactional
  @org.springframework.data.jpa.repository.Query("UPDATE UserEntity u SET u.cheerPoints = COALESCE(u.cheerPoints, 0) + :points WHERE u.id = :userId")
  void modifyCheerPoints(@org.springframework.data.repository.query.Param("userId") Long userId,
      @org.springframework.data.repository.query.Param("points") int points);

  @Query("""
      SELECT u.id FROM UserEntity u
      WHERE u.pendingDeletion = true AND u.deletionScheduledFor <= :cutoff
      ORDER BY u.id
      """)
  List<Long> findDuePendingDeletionUserIds(@Param("cutoff") java.time.LocalDateTime cutoff);

  /** Pending deletions whose due time is at or before the cutoff, i.e. still not finalized. */
  @Query("""
      SELECT COUNT(u) FROM UserEntity u
      WHERE u.pendingDeletion = true AND u.deletionScheduledFor <= :cutoff
      """)
  long countStaleDeferredDeletions(@Param("cutoff") java.time.LocalDateTime cutoff);

  @Query("""
      SELECT u.id FROM UserEntity u
      WHERE u.pendingDeletion = true AND u.deletionScheduledFor <= :cutoff
      ORDER BY u.deletionScheduledFor, u.id
      """)
  List<Long> findStaleDeferredDeletionUserIds(@Param("cutoff") java.time.LocalDateTime cutoff,
      org.springframework.data.domain.Pageable page);

  /** Content retries whose marker is at or before the cutoff, i.e. the retry loop has not reached them. */
  @Query("""
      SELECT COUNT(u) FROM UserEntity u
      WHERE u.contentAnonymizationRetryAt IS NOT NULL AND u.contentAnonymizationRetryAt <= :cutoff
      """)
  long countStaleContentRetries(@Param("cutoff") java.time.LocalDateTime cutoff);

  @Query("""
      SELECT u.id FROM UserEntity u
      WHERE u.contentAnonymizationRetryAt IS NOT NULL AND u.contentAnonymizationRetryAt <= :cutoff
      ORDER BY u.contentAnonymizationRetryAt, u.id
      """)
  List<Long> findStaleContentRetryUserIds(@Param("cutoff") java.time.LocalDateTime cutoff,
      org.springframework.data.domain.Pageable page);

  @Query("""
      SELECT u.id FROM UserEntity u
      WHERE u.contentAnonymizationRetryAt IS NOT NULL AND u.contentAnonymizationRetryAt <= :cutoff
      ORDER BY u.contentAnonymizationRetryAt, u.id
      """)
  @Transactional(readOnly = true)
  List<Long> findDueContentAnonymizationIds(@Param("cutoff") java.time.LocalDateTime cutoff,
                                            org.springframework.data.domain.Pageable pageable);

  @Query("""
      SELECT u.id FROM UserEntity u
      WHERE u.enabled = true
        AND u.pendingDeletion = false
        AND u.favoriteTeam.teamId IN :teamIds
      ORDER BY u.id ASC
      """)
  @Transactional(readOnly = true)
  List<Long> findActiveUserIdsByFavoriteTeamIds(@Param("teamIds") java.util.Collection<String> teamIds);
}
