package com.example.media.service;

import com.example.cheerboard.storage.strategy.StorageObjectIdentity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Reference registration primitive; it does not establish that an audit or writer inventory is complete. */
@Service
@RequiredArgsConstructor
public class PhysicalMediaReferenceService {
    private final PhysicalMediaRegistry registry;
    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;

    public record Reference(String sourceKind, String sourceId, java.util.UUID sourceGeneration, StorageObjectIdentity object) {}
    public record ReferenceCreation<T>(T value, Collection<Reference> references) {}
    private record Source(String kind, String id, java.util.UUID generation) {}
    private record SourceBinding(String objectHash, boolean retired) {}

    @Transactional(propagation = Propagation.MANDATORY)
    public void addAll(Collection<Reference> references) {
        applyChanges(List.of(), references);
    }

    /** The callback may insert source rows but must not acquire parent, user, or asset locks. */
    @Transactional(propagation = Propagation.MANDATORY)
    public <T> T createWithReferences(Collection<StorageObjectIdentity> identities,
            Supplier<ReferenceCreation<T>> create) {
        Objects.requireNonNull(create, "create");
        var locked = registry.lockOrRegisterAll(identities);
        if (locked.isEmpty()) throw new IllegalArgumentException("At least one reference target is required");
        var byHash = new java.util.HashMap<String, com.example.media.entity.PhysicalMediaObject>();
        for (var object : locked) {
            requireReferenceAllowed(object);
            byHash.put(object.getObjectHash(), object);
        }
        var result = Objects.requireNonNull(create.get(), "reference creation");
        var references = validateAndOrder(result.references());
        var used = new java.util.HashSet<String>();
        for (var ref : references.values()) {
            var object = byHash.get(ref.object().digest());
            if (object == null || !object.getPhysicalBucket().equals(ref.object().bucket())
                    || !object.getObjectKey().equals(ref.object().key())) {
                throw new IllegalArgumentException("Created reference was not among the locked targets");
            }
            used.add(object.getObjectHash());
        }
        if (!used.equals(byHash.keySet())) throw new IllegalArgumentException("Every locked target requires a reference");
        entityManager.flush();
        for (var ref : references.values()) {
            if (!findSource(ref).isEmpty()) throw new IllegalStateException("Created source generation is already registered");
            insertReference(ref, byHash.get(ref.object().digest()));
        }
        for (var object : locked) entityManager.refresh(object, LockModeType.PESSIMISTIC_WRITE);
        return result.value();
    }

    /** Remove only the specified immutable source generation and expected object. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void removeAll(Collection<Reference> references) {
        applyChanges(references, List.of());
    }

    /** Apply the complete replacement under one ordered object lock set and one transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void replaceAll(Collection<Reference> removals, Collection<Reference> additions) {
        applyChanges(removals, additions);
    }

    private void applyChanges(Collection<Reference> removals, Collection<Reference> additions) {
        var added = validateAndOrder(additions);
        var ordered = validateAndOrder(removals);
        for (var entry : added.entrySet()) {
            if (ordered.putIfAbsent(entry.getKey(), entry.getValue()) != null) {
                throw new IllegalArgumentException("A source generation cannot be added and removed together");
            }
        }
        var identities = ordered.values().stream().map(Reference::object).toList();
        var locked = added.isEmpty() ? registry.lockExistingAll(identities) : registry.lockOrRegisterAll(identities);
        var byHash = new java.util.HashMap<String, com.example.media.entity.PhysicalMediaObject>();
        locked.forEach(object -> byHash.put(object.getObjectHash(), object));
        var removedHashes = new java.util.HashSet<String>();
        for (var entry : ordered.entrySet()) {
            var ref = entry.getValue();
            var object = byHash.get(ref.object().digest());
            if (added.containsKey(entry.getKey())) {
                insertReference(ref, object);
                continue;
            }
            List<SourceBinding> existing = findSource(ref);
            if (existing.isEmpty()) throw new IllegalStateException("Physical media source generation is not registered");
            if (existing.size() != 1 || !existing.getFirst().objectHash().equals(ref.object().digest())) {
                throw new IllegalStateException("Physical media source is bound to another object");
            }
            if (existing.getFirst().retired()) continue;
            if (object.getState() != PhysicalObjectLifecycle.State.ACTIVE
                    && object.getState() != PhysicalObjectLifecycle.State.HOLD_UNVERIFIED) {
                throw new IllegalStateException("Physical object cannot remove references");
            }
            int retired = jdbc.update("UPDATE physical_media_refs SET retired = ? WHERE source_kind = ? AND source_id = ? AND source_generation = ? AND object_hash = ? AND retired = ?",
                    true, ref.sourceKind(), ref.sourceId(), ref.sourceGeneration().toString(), ref.object().digest(), false);
            if (retired != 1) throw new IllegalStateException("Physical media source changed during removal");
            advanceRevision(object);
            removedHashes.add(ref.object().digest());
        }
        for (var object : locked) {
            if (!removedHashes.contains(object.getObjectHash())) continue;
            Long remaining = jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ? AND retired = ?",
                    Long.class, object.getObjectHash(), false);
            if (remaining == null) throw new IllegalStateException("Physical media reference count is unavailable");
            boolean last = remaining == 0;
            String nextState = object.getState().name();
            if (object.getState() == PhysicalObjectLifecycle.State.ACTIVE && last) {
                // Retiring the last reference does not establish who owns a physical deletion retry.
                nextState = PhysicalObjectLifecycle.State.HOLD_UNVERIFIED.name();
            }
            boolean deletionRequested = object.isDeletionRequested() || last;
            int updated = jdbc.update("UPDATE physical_media_objects SET state = ?, deletion_requested = ?, "
                            + "updated_at = CURRENT_TIMESTAMP WHERE object_hash = ? AND state = ?",
                    nextState, deletionRequested, object.getObjectHash(), object.getState().name());
            if (updated != 1) throw new IllegalStateException("Physical media state changed during removal");
        }
        for (var object : locked) {
            entityManager.refresh(object, LockModeType.PESSIMISTIC_WRITE);
        }
    }

    private void requireReferenceAllowed(com.example.media.entity.PhysicalMediaObject object) {
        if (object == null || object.getState() != PhysicalObjectLifecycle.State.ACTIVE || object.getAuditGeneration() <= 0
                || object.getPurgeFenceState() != com.example.media.entity.PhysicalMediaObject.PurgeFenceState.CLEAR) {
            throw new IllegalStateException("Physical object cannot accept references");
        }
    }

    private void insertReference(Reference ref, com.example.media.entity.PhysicalMediaObject object) {
        requireReferenceAllowed(object);
        List<SourceBinding> existing = findSource(ref);
        if (!existing.isEmpty()) {
            if (existing.size() != 1 || !existing.getFirst().objectHash().equals(ref.object().digest())) {
                throw new IllegalStateException("Physical media source is already bound to another object");
            }
            if (existing.getFirst().retired()) throw new IllegalStateException("Physical media source generation is retired");
            return;
        }
        jdbc.update("INSERT INTO physical_media_refs (source_kind, source_id, source_generation, object_hash) VALUES (?, ?, ?, ?)",
                ref.sourceKind(), ref.sourceId(), ref.sourceGeneration().toString(), ref.object().digest());
        advanceRevision(object);
    }

    private void advanceRevision(com.example.media.entity.PhysicalMediaObject object) {
        int updated = jdbc.update("""
                UPDATE physical_media_objects SET reference_revision = reference_revision + 1, updated_at = CURRENT_TIMESTAMP
                WHERE object_hash = ? AND state = ? AND reference_revision < 9223372036854775807
                """, object.getObjectHash(), object.getState().name());
        if (updated != 1) throw new IllegalStateException("Physical media reference revision cannot advance");
    }

    private List<SourceBinding> findSource(Reference ref) {
        return jdbc.query("SELECT object_hash, retired FROM physical_media_refs WHERE source_kind = ? AND source_id = ? AND source_generation = ?",
                (rs, row) -> new SourceBinding(rs.getString(1), rs.getBoolean(2)),
                ref.sourceKind(), ref.sourceId(), ref.sourceGeneration().toString());
    }

    private static TreeMap<Source, Reference> validateAndOrder(Collection<Reference> references) {
        Objects.requireNonNull(references, "references");
        var unique = new TreeMap<Source, Reference>(Comparator.comparing(Source::kind)
                .thenComparing(Source::id).thenComparing(source -> source.generation().toString()));
        for (Reference ref : references) {
            Objects.requireNonNull(ref, "reference");
            Objects.requireNonNull(ref.object(), "reference object");
            Objects.requireNonNull(ref.sourceGeneration(), "source generation");
            if (ref.sourceKind() == null || !ref.sourceKind().matches("[A-Z][A-Z0-9_]{0,31}")
                    || ref.sourceId() == null || ref.sourceId().isBlank() || ref.sourceId().length() > 128
                    || ref.sourceId().chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Invalid physical media source identity");
            }
            var prior = unique.putIfAbsent(new Source(ref.sourceKind(), ref.sourceId(), ref.sourceGeneration()), ref);
            if (prior != null && !prior.object().equals(ref.object())) {
                throw new IllegalArgumentException("One source cannot refer to multiple physical objects");
            }
        }
        return unique;
    }
}
