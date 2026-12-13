package com.example.media.service;

import com.example.cheerboard.storage.strategy.StorageObjectIdentity;
import com.example.media.entity.PhysicalMediaObject;
import java.util.Collection;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Primitive only: safe deletion still requires a complete writer inventory and audited references. */
@Service
@RequiredArgsConstructor
public class PhysicalMediaPurgeFenceService {
    private final PhysicalMediaRegistry registry;
    private final JdbcTemplate jdbc;
    private final jakarta.persistence.EntityManager entityManager;

    /** Fences audited, unreferenced objects; a fenced object does not prove retry ownership. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void fenceUnreferencedTargets(Collection<StorageObjectIdentity> identities) {
        var objects = registry.lockOrRegisterAll(identities);
        for (var object : objects) {
            if (object.getState() != PhysicalObjectLifecycle.State.ACTIVE || object.getAuditGeneration() <= 0
                    || object.getPurgeFenceState() != PhysicalMediaObject.PurgeFenceState.CLEAR) {
                throw new IllegalStateException("Physical media purge target is not verified");
            }
            Long references = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ? AND retired = ?",
                    Long.class, object.getObjectHash(), false);
            if (references == null || references != 0) {
                throw new IllegalStateException("Physical media purge target is referenced");
            }
        }
        for (var object : objects) {
            int updated = jdbc.update("UPDATE physical_media_objects SET purge_fence_state = 'FENCED', updated_at = CURRENT_TIMESTAMP "
                            + "WHERE object_hash = ? AND state = 'ACTIVE' AND audit_generation > 0 "
                            + "AND purge_fence_state = 'CLEAR'", object.getObjectHash());
            if (updated != 1) throw new IllegalStateException("Physical media purge fence changed");
            entityManager.refresh(object, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        }
    }
}
