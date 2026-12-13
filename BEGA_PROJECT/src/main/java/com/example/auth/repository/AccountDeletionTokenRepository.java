package com.example.auth.repository;

import com.example.auth.entity.AccountDeletionToken;
import java.time.LocalDateTime;
import java.util.Optional;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface AccountDeletionTokenRepository extends JpaRepository<AccountDeletionToken, Long> {

    Optional<AccountDeletionToken> findByToken(String token);

    @Query("select deletionToken.user.id from AccountDeletionToken deletionToken where deletionToken.token = :token")
    Optional<Long> findUserIdByToken(@Param("token") String token);

    Optional<AccountDeletionToken> findByTokenAndUser_Id(String token, Long userId);

    void deleteByUser_Id(Long userId);

    @Modifying
    @Query("update AccountDeletionToken deletionToken set deletionToken.token = :digest, "
            + "deletionToken.used = true, deletionToken.expiryDate = :receiptExpiry "
            + "where deletionToken.token = :token and deletionToken.user.id = :userId "
            + "and deletionToken.used = false and deletionToken.expiryDate > :now")
    int claimRecoveryToken(
            @Param("token") String token,
            @Param("userId") Long userId,
            @Param("digest") String digest,
            @Param("now") LocalDateTime now,
            @Param("receiptExpiry") LocalDateTime receiptExpiry);

    @Query("select case when count(deletionToken) > 0 then true else false end "
            + "from AccountDeletionToken deletionToken "
            + "where deletionToken.user.id = :userId "
            + "and (deletionToken.token = :rawToken or deletionToken.token = :digest) "
            + "and deletionToken.used = true and deletionToken.expiryDate > :now")
    boolean existsActiveRecoveryReceipt(
            @Param("rawToken") String rawToken,
            @Param("digest") String digest,
            @Param("userId") Long userId,
            @Param("now") LocalDateTime now);

    @Modifying
    @Transactional
    @Query("delete from AccountDeletionToken deletionToken "
            + "where deletionToken.used = true and deletionToken.expiryDate <= :cutoff")
    int deleteExpiredRecoveryReceipts(@Param("cutoff") LocalDateTime cutoff);
}
