package com.example.media.service;

import com.example.media.entity.PhysicalMediaObject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Reservation groundwork only; a returned reservation is not permission to dispatch storage I/O. */
@Service
@RequiredArgsConstructor
public class PhysicalMediaPurgeReservationService {
    private final PhysicalMediaRegistry registry;
    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;

    private record Source(String kind, String id, String generation) {}
    private record Binding(String objectHash, boolean retired) {}

    /** Caller must lock and validate business source rows before entering, and retire them in the same transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, String> reserve(UUID operationId, Collection<PhysicalMediaReferenceService.Reference> requested) {
        Objects.requireNonNull(operationId, "operationId");
        Objects.requireNonNull(requested, "requested");
        var sources = new TreeMap<Source, PhysicalMediaReferenceService.Reference>(Comparator.comparing(Source::kind)
                .thenComparing(Source::id).thenComparing(Source::generation));
        for (var ref : requested) {
            Objects.requireNonNull(ref, "reference");
            Objects.requireNonNull(ref.object(), "object");
            Objects.requireNonNull(ref.sourceGeneration(), "source generation");
            if (ref.sourceKind() == null || !ref.sourceKind().matches("[A-Z][A-Z0-9_]{0,31}")
                    || ref.sourceId() == null || ref.sourceId().isBlank() || ref.sourceId().length() > 128
                    || ref.sourceId().chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Invalid physical media source identity");
            }
            var source = new Source(ref.sourceKind(), ref.sourceId(), ref.sourceGeneration().toString());
            if (sources.putIfAbsent(source, ref) != null) throw new IllegalArgumentException("Duplicate purge source");
        }
        if (sources.isEmpty()) throw new IllegalArgumentException("Purge operation requires sources");
        var objects = registry.lockExistingAll(sources.values().stream().map(PhysicalMediaReferenceService.Reference::object).toList());
        var byHash = new HashMap<String, PhysicalMediaObject>();
        objects.forEach(object -> byHash.put(object.getObjectHash(), object));
        String operation = operationId.toString();
        Integer existing = jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_purge_ops WHERE operation_id = ?", Integer.class, operation);
        if (existing != null && existing == 1) return verifyRetry(operation, sources, byHash);

        for (var object : objects) {
            if (object.getState() != PhysicalObjectLifecycle.State.ACTIVE || object.getAuditGeneration() <= 0
                    || object.getPurgeFenceState() != PhysicalMediaObject.PurgeFenceState.CLEAR) {
                throw new IllegalStateException("Purge target is not verified and active");
            }
        }
        for (var entry : sources.entrySet()) {
            var binding = binding(entry.getKey());
            if (binding == null || binding.retired() || !binding.objectHash().equals(entry.getValue().object().digest())) {
                throw new IllegalStateException("Purge source binding is missing, retired, or changed");
            }
        }
        jdbc.update("INSERT INTO physical_media_purge_ops (operation_id) VALUES (?)", operation);
        for (var entry : sources.entrySet()) {
            var source = entry.getKey();
            String hash = entry.getValue().object().digest();
            jdbc.update("INSERT INTO physical_media_purge_sources (operation_id, source_kind, source_id, source_generation, object_hash) VALUES (?, ?, ?, ?, ?)",
                    operation, source.kind(), source.id(), source.generation(), hash);
            if (jdbc.update("UPDATE physical_media_refs SET retired = ? WHERE source_kind = ? AND source_id = ? AND source_generation = ? AND object_hash = ? AND retired = ?",
                    true, source.kind(), source.id(), source.generation(), hash, false) != 1) {
                throw new IllegalStateException("Purge source changed during reservation");
            }
            if (jdbc.update("UPDATE physical_media_objects SET reference_revision = reference_revision + 1, updated_at = CURRENT_TIMESTAMP WHERE object_hash = ? AND state = 'ACTIVE' AND reference_revision < 9223372036854775807", hash) != 1) {
                throw new IllegalStateException("Physical media reference revision cannot advance");
            }
        }
        var outcomes = new TreeMap<String, String>();
        for (var object : objects) {
            String hash = object.getObjectHash();
            Long remaining = jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ? AND retired = ?", Long.class, hash, false);
            if (remaining == null) throw new IllegalStateException("Reference count unavailable");
            String outcome = remaining == 0 ? "RESERVED" : "SHARED";
            jdbc.update("INSERT INTO physical_media_purge_targets (operation_id, object_hash, outcome) VALUES (?, ?, ?)", operation, hash, outcome);
            if (remaining == 0) {
                jdbc.update("INSERT INTO physical_media_purge_owners (object_hash, operation_id, outcome) VALUES (?, ?, 'RESERVED')", hash, operation);
                if (jdbc.update("UPDATE physical_media_objects SET state = 'DELETE_PENDING', purge_fence_state = 'FENCED', deletion_requested = ?, updated_at = CURRENT_TIMESTAMP WHERE object_hash = ? AND state = 'ACTIVE' AND purge_fence_state = 'CLEAR'", true, hash) != 1) {
                    throw new IllegalStateException("Purge target changed during reservation");
                }
            }
            entityManager.refresh(object, LockModeType.PESSIMISTIC_WRITE);
            outcomes.put(hash, outcome);
        }
        return Map.copyOf(outcomes);
    }

    private Map<String, String> verifyRetry(String operation, Map<Source, PhysicalMediaReferenceService.Reference> requested,
            Map<String, PhysicalMediaObject> objects) {
        var saved = jdbc.query("SELECT source_kind, source_id, source_generation, object_hash FROM physical_media_purge_sources WHERE operation_id = ?",
                (rs, row) -> Map.entry(new Source(rs.getString(1), rs.getString(2), rs.getString(3)), rs.getString(4)), operation);
        var savedBySource = new HashMap<Source, String>();
        saved.forEach(entry -> savedBySource.put(entry.getKey(), entry.getValue()));
        if (savedBySource.size() != requested.size()) throw new IllegalStateException("Purge retry source set changed");
        for (var entry : requested.entrySet()) {
            String hash = entry.getValue().object().digest();
            var binding = binding(entry.getKey());
            if (!hash.equals(savedBySource.get(entry.getKey())) || binding == null || !binding.retired()
                    || !hash.equals(binding.objectHash())) throw new IllegalStateException("Purge retry binding changed");
        }
        var targets = jdbc.query("SELECT object_hash, outcome FROM physical_media_purge_targets WHERE operation_id = ?",
                (rs, row) -> Map.entry(rs.getString(1), rs.getString(2)), operation);
        var results = new HashMap<String, String>();
        targets.forEach(entry -> results.put(entry.getKey(), entry.getValue()));
        if (!results.keySet().equals(objects.keySet())) throw new IllegalStateException("Purge retry target set changed");
        for (var entry : results.entrySet()) {
            if (!entry.getValue().equals("RESERVED")) continue;
            Integer owners = jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_purge_owners WHERE object_hash = ? AND operation_id = ?", Integer.class, entry.getKey(), operation);
            var object = objects.get(entry.getKey());
            if (owners == null || owners != 1 || object.getPurgeFenceState() != PhysicalMediaObject.PurgeFenceState.FENCED
                    || object.getAuditGeneration() <= 0 || !object.isDeletionRequested()
                    || (object.getState() != PhysicalObjectLifecycle.State.DELETE_PENDING
                        && object.getState() != PhysicalObjectLifecycle.State.DELETE_CLAIMED
                        && object.getState() != PhysicalObjectLifecycle.State.DELETED)) {
                throw new IllegalStateException("Purge retry ownership is unavailable");
            }
        }
        return Map.copyOf(results);
    }

    private Binding binding(Source source) {
        List<Binding> rows = jdbc.query("SELECT object_hash, retired FROM physical_media_refs WHERE source_kind = ? AND source_id = ? AND source_generation = ?",
                (rs, row) -> new Binding(rs.getString(1), rs.getBoolean(2)), source.kind(), source.id(), source.generation());
        if (rows.size() > 1) throw new IllegalStateException("Ambiguous purge source binding");
        return rows.isEmpty() ? null : rows.getFirst();
    }
}
