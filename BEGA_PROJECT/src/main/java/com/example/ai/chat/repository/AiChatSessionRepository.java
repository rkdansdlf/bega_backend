package com.example.ai.chat.repository;

import com.example.ai.chat.entity.AiChatSession;
import java.util.List;
import java.util.Optional;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AiChatSessionRepository extends JpaRepository<AiChatSession, Long> {

    List<AiChatSession> findByUserIdOrderByLastMessageAtDescCreatedAtDesc(Long userId);

    Optional<AiChatSession> findByIdAndUserId(Long id, Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select session from AiChatSession session where session.id = :id and session.userId = :userId")
    Optional<AiChatSession> findByIdAndUserIdForUpdate(@Param("id") Long id, @Param("userId") Long userId);

    void deleteByUserId(Long userId);
}
