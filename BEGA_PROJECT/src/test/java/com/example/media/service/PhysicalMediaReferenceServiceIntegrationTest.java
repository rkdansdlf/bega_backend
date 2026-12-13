package com.example.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.cheerboard.storage.strategy.StorageObjectIdentity;
import com.example.media.repository.PhysicalMediaObjectLockRepository;
import com.example.media.entity.PhysicalMediaObject;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@DataJpaTest
@Import({PhysicalMediaReferenceService.class, PhysicalMediaRegistry.class, PhysicalMediaCreationLock.class,
        PhysicalMediaObjectLockRepository.class, PhysicalMediaPurgeFenceService.class, PhysicalMediaPurgeReservationService.class})
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:physical_reference_test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;LOCK_TIMEOUT=30000",
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PhysicalMediaReferenceServiceIntegrationTest {
    @Autowired PhysicalMediaReferenceService references;
    @Autowired PhysicalMediaRegistry registry;
    @Autowired PhysicalMediaPurgeFenceService fences;
    @Autowired PhysicalMediaPurgeReservationService reservations;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired PlatformTransactionManager transactions;

    @BeforeEach
    void prepare() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS physical_media_refs (source_kind VARCHAR(32) NOT NULL, source_id VARCHAR(128) NOT NULL, source_generation VARCHAR(36) NOT NULL, object_hash VARCHAR(64) NOT NULL, retired BOOLEAN DEFAULT FALSE NOT NULL, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL, PRIMARY KEY(source_kind, source_id, source_generation))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS physical_test_sources (source_id VARCHAR(128) PRIMARY KEY)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS physical_media_purge_ops (operation_id VARCHAR(36) PRIMARY KEY)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS physical_media_purge_sources (operation_id VARCHAR(36) NOT NULL, source_kind VARCHAR(32) NOT NULL, source_id VARCHAR(128) NOT NULL, source_generation VARCHAR(36) NOT NULL, object_hash VARCHAR(64) NOT NULL, PRIMARY KEY(source_kind, source_id, source_generation))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS physical_media_purge_targets (operation_id VARCHAR(36) NOT NULL, object_hash VARCHAR(64) NOT NULL, outcome VARCHAR(8) NOT NULL, PRIMARY KEY(operation_id, object_hash))");
        jdbc.execute("CREATE TABLE IF NOT EXISTS physical_media_purge_owners (object_hash VARCHAR(64) PRIMARY KEY, operation_id VARCHAR(36) NOT NULL, outcome VARCHAR(8) NOT NULL)");
        for (int id = 0; id < 64; id++) {
            jdbc.update("MERGE INTO physical_media_lock_stripes (stripe_id) KEY(stripe_id) VALUES (?)", id);
        }
    }

    @Test
    void reservationRetiresExactSourcesAndOnlyTheRecordedOwnerCanRetry() {
        var object = activeObject();
        var first = reference(object);
        var second = reference(object);
        var operation = UUID.randomUUID();
        transaction().executeWithoutResult(status -> references.addAll(List.of(first, second)));
        assertThat(transaction().<java.util.Map<String, String>>execute(status -> reservations.reserve(operation, List.of(first, second))))
                .containsEntry(object.digest(), "RESERVED");
        assertThat(state(object)).isEqualTo("DELETE_PENDING");
        assertThat(jdbc.queryForObject("SELECT operation_id FROM physical_media_purge_owners WHERE object_hash = ?",
                String.class, object.digest())).isEqualTo(operation.toString());
        assertThat(transaction().<java.util.Map<String, String>>execute(status -> reservations.reserve(operation, List.of(second, first))))
                .containsEntry(object.digest(), "RESERVED");
        assertThatThrownBy(() -> transaction().execute(status -> reservations.reserve(operation, List.of(first))))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> transaction().execute(status -> reservations.reserve(UUID.randomUUID(), List.of(first, second))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void reservationRetryRejectsReservedTargetMovedToReconciliationHold() {
        var object = activeObject();
        var ref = reference(object);
        var operation = UUID.randomUUID();
        transaction().executeWithoutResult(status -> references.addAll(List.of(ref)));
        transaction().executeWithoutResult(status -> reservations.reserve(operation, List.of(ref)));
        jdbc.update("UPDATE physical_media_objects SET state = 'HOLD_UNVERIFIED' WHERE object_hash = ?", object.digest());

        assertThatThrownBy(() -> transaction().execute(status -> reservations.reserve(operation, List.of(ref))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void reservationOfSharedObjectKeepsItActiveAndOnlyRetiresRequestedSource() {
        var object = activeObject();
        var first = reference(object);
        var second = reference(object);
        transaction().executeWithoutResult(status -> references.addAll(List.of(first, second)));
        var operation = UUID.randomUUID();
        assertThat(transaction().<java.util.Map<String, String>>execute(status -> reservations.reserve(operation, List.of(first))))
                .containsEntry(object.digest(), "SHARED");
        assertThat(state(object)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ? AND retired = ?",
                Long.class, object.digest(), false)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_purge_owners WHERE object_hash = ?",
                Long.class, object.digest())).isZero();
        assertThat(transaction().<java.util.Map<String, String>>execute(status -> reservations.reserve(operation, List.of(first))))
                .containsEntry(object.digest(), "SHARED");
    }

    @Test
    void invalidBatchRollsBackEveryRetirementAndReservation() {
        var firstObject = activeObject();
        var secondObject = activeObject();
        var first = reference(firstObject);
        var second = reference(secondObject);
        transaction().executeWithoutResult(status -> references.addAll(List.of(first, second)));
        jdbc.update("UPDATE physical_media_objects SET purge_fence_state = 'UNKNOWN' WHERE object_hash = ?", secondObject.digest());
        var operation = UUID.randomUUID();
        assertThatThrownBy(() -> transaction().execute(status -> reservations.reserve(operation, List.of(first, second))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_purge_ops WHERE operation_id = ?", Long.class,
                operation.toString())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash IN (?, ?) AND retired = ?",
                Long.class, firstObject.digest(), secondObject.digest(), false)).isEqualTo(2L);
        assertThat(state(firstObject)).isEqualTo("ACTIVE");
    }

    @Test
    void rollbackAfterReservationRestoresReferencesAndLeavesNoOwner() {
        var object = activeObject();
        var ref = reference(object);
        var operation = UUID.randomUUID();
        transaction().executeWithoutResult(status -> references.addAll(List.of(ref)));
        transaction().executeWithoutResult(status -> {
            reservations.reserve(operation, List.of(ref));
            status.setRollbackOnly();
        });
        assertThat(state(object)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ? AND retired = ?",
                Long.class, object.digest(), false)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_purge_ops WHERE operation_id = ?",
                Long.class, operation.toString())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_purge_owners WHERE object_hash = ?",
                Long.class, object.digest())).isZero();
    }

    @Test
    void caughtReservationFailureMarksOuterTransactionRollbackOnly() {
        var object = activeObject();
        var ref = reference(object);
        var missing = reference(object);
        var operation = UUID.randomUUID();
        transaction().executeWithoutResult(status -> references.addAll(List.of(ref)));
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> {
            jdbc.update("INSERT INTO physical_test_sources (source_id) VALUES (?)", operation.toString());
            try {
                reservations.reserve(operation, List.of(ref, missing));
            } catch (IllegalStateException ignored) {
                // An outer caller must not commit earlier writes after failed reservation.
            }
        })).isInstanceOf(org.springframework.transaction.UnexpectedRollbackException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_test_sources WHERE source_id = ?",
                Long.class, operation.toString())).isZero();
        assertThat(state(object)).isEqualTo("ACTIVE");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void reservationAndNewReferenceSerializeInBothOrders(boolean reservationFirst) throws Exception {
        var object = activeObject();
        var oldRef = reference(object);
        var newRef = reference(object);
        var operation = UUID.randomUUID();
        transaction().executeWithoutResult(status -> references.addAll(List.of(oldRef)));
        var acquired = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var secondStarted = new CountDownLatch(1);
        var firstSession = new AtomicLong();
        var secondSession = new AtomicLong();
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> transaction().execute(status -> {
                firstSession.set(sessionId());
                if (reservationFirst) reservations.reserve(operation, List.of(oldRef));
                else references.addAll(List.of(newRef));
                acquired.countDown();
                await(release);
                return null;
            }));
            try {
                assertThat(acquired.await(10, TimeUnit.SECONDS)).isTrue();
                var second = workers.submit(() -> transaction().execute(status -> {
                    secondSession.set(sessionId());
                    secondStarted.countDown();
                    if (reservationFirst) references.addAll(List.of(newRef));
                    else reservations.reserve(operation, List.of(oldRef));
                    return null;
                }));
                assertThat(secondStarted.await(10, TimeUnit.SECONDS)).isTrue();
                awaitBlockedBy(secondSession.get(), firstSession.get());
                release.countDown();
                first.get(10, TimeUnit.SECONDS);
                if (reservationFirst) {
                    assertThatThrownBy(() -> second.get(10, TimeUnit.SECONDS))
                            .hasCauseInstanceOf(IllegalStateException.class);
                    assertThat(state(object)).isEqualTo("DELETE_PENDING");
                } else {
                    second.get(10, TimeUnit.SECONDS);
                    assertThat(state(object)).isEqualTo("ACTIVE");
                }
                assertThat(jdbc.queryForObject("SELECT outcome FROM physical_media_purge_targets WHERE operation_id = ?",
                        String.class, operation.toString())).isEqualTo(reservationFirst ? "RESERVED" : "SHARED");
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void duplicateReferenceIsIdempotentAndAdvancesRevisionOnlyOnce() {
        var object = activeObject();
        var ref = reference(object);
        transaction().executeWithoutResult(status -> references.addAll(List.of(ref, ref)));
        transaction().executeWithoutResult(status -> references.addAll(List.of(ref)));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE source_kind = ? AND source_id = ?",
                Integer.class, ref.sourceKind(), ref.sourceId())).isEqualTo(1);
        assertThat(revision(object)).isEqualTo(1L);
    }

    @Test
    void sourceCreationAndReferenceCommitTogetherUnderOneRegistryLock() {
        var object = activeObject();
        var ref = reference(object);
        String value = transaction().execute(status -> references.createWithReferences(List.of(object), () -> {
            jdbc.update("INSERT INTO physical_test_sources (source_id) VALUES (?)", ref.sourceId());
            return new PhysicalMediaReferenceService.ReferenceCreation<>("created", List.of(ref));
        }));
        assertThat(value).isEqualTo("created");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_test_sources WHERE source_id = ?", Long.class, ref.sourceId())).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE source_id = ?", Long.class, ref.sourceId())).isEqualTo(1L);
        assertThat(revision(object)).isEqualTo(1L);
    }

    @Test
    void realImageSourcesRegisterTheirPersistedGenerationsInTheSameTransaction() {
        var object = activeObject();
        Long postId = transaction().execute(status -> {
            var user = com.example.auth.entity.UserEntity.builder().uniqueId(UUID.randomUUID())
                    .handle("gen-" + UUID.randomUUID().toString().substring(0, 8))
                    .name("Synthetic").email(UUID.randomUUID() + "@example.invalid")
                    .role("ROLE_USER").enabled(true).build();
            var team = com.example.kbo.entity.TeamEntity.builder().teamId("GP")
                    .teamName("Synthetic").teamShortName("GP").city("Synthetic").build();
            entityManager.persist(user);
            entityManager.persist(team);
            var post = com.example.cheerboard.domain.CheerPost.builder().author(user).team(team)
                    .content("synthetic").build();
            entityManager.persist(post);
            entityManager.flush();
            return post.getId();
        });
        var created = transaction().execute(status -> references.createWithReferences(List.of(object), () -> {
            var post = entityManager.getReference(com.example.cheerboard.domain.CheerPost.class, postId);
            var image = com.example.cheerboard.storage.entity.PostImage.builder().post(post)
                    .storagePath(object.key()).mimeType("image/webp").bytes(1L).build();
            var photo = com.example.BegaDiary.Entity.SeatViewPhoto.builder().userId(1L).storagePath(object.key())
                    .sourceType(com.example.BegaDiary.Entity.SeatViewPhoto.SourceType.DIARY_UPLOAD).build();
            entityManager.persist(image);
            entityManager.persist(photo);
            entityManager.flush();
            var imageRef = new PhysicalMediaReferenceService.Reference("POST_IMAGE", image.getId().toString(),
                    UUID.fromString(image.getSourceGeneration()), object);
            var photoRef = new PhysicalMediaReferenceService.Reference("SEAT_VIEW", photo.getId().toString(),
                    UUID.fromString(photo.getSourceGeneration()), object);
            return new PhysicalMediaReferenceService.ReferenceCreation<>(List.of(imageRef, photoRef),
                    List.of(imageRef, photoRef));
        }));
        assertThat(created).hasSize(2);
        for (var ref : created) {
            String table = ref.sourceKind().equals("POST_IMAGE") ? "post_images" : "seat_view_photo";
            assertThat(jdbc.queryForObject("SELECT source_generation FROM " + table + " WHERE id = ?", String.class,
                    Long.valueOf(ref.sourceId()))).isEqualTo(ref.sourceGeneration().toString());
            assertThat(jdbc.queryForObject("SELECT source_generation FROM physical_media_refs WHERE source_kind = ? AND source_id = ?",
                    String.class, ref.sourceKind(), ref.sourceId())).isEqualTo(ref.sourceGeneration().toString());
        }
    }

    @Test
    void realSeatViewSourceAndRegisteredGenerationRollBackTogether() {
        var object = activeObject();
        var sourceId = new AtomicLong();
        var generation = new AtomicReference<String>();
        transaction().executeWithoutResult(status -> {
            references.createWithReferences(List.of(object), () -> {
                var photo = com.example.BegaDiary.Entity.SeatViewPhoto.builder().userId(1L).storagePath(object.key())
                        .sourceType(com.example.BegaDiary.Entity.SeatViewPhoto.SourceType.DIARY_UPLOAD).build();
                entityManager.persist(photo);
                entityManager.flush();
                sourceId.set(photo.getId());
                generation.set(photo.getSourceGeneration());
                var ref = new PhysicalMediaReferenceService.Reference("SEAT_VIEW", photo.getId().toString(),
                        UUID.fromString(photo.getSourceGeneration()), object);
                return new PhysicalMediaReferenceService.ReferenceCreation<>(null, List.of(ref));
            });
            status.setRollbackOnly();
        });
        assertThat(sourceId.get()).isPositive();
        assertThat(generation.get()).isNotBlank();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM seat_view_photo WHERE id = ?", Long.class, sourceId.get())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE source_kind = ? AND source_id = ? AND source_generation = ?",
                Long.class, "SEAT_VIEW", Long.toString(sourceId.get()), generation.get())).isZero();
        assertThat(revision(object)).isZero();
    }

    @Test
    void sourceCreationRollsBackWhenReferenceDoesNotMatchLockedTarget() {
        var object = activeObject();
        var other = activeObject();
        var ref = reference(other);
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> references.createWithReferences(List.of(object), () -> {
            jdbc.update("INSERT INTO physical_test_sources (source_id) VALUES (?)", ref.sourceId());
            return new PhysicalMediaReferenceService.ReferenceCreation<>("ignored", List.of(ref));
        }))).isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_test_sources WHERE source_id = ?", Long.class, ref.sourceId())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE source_id = ?", Long.class, ref.sourceId())).isZero();
    }

    @Test
    void sourceCreationRejectsExistingGenerationAndRollsBackNewSourceRow() {
        var object = activeObject();
        var ref = reference(object);
        transaction().executeWithoutResult(status -> references.addAll(List.of(ref)));
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> references.createWithReferences(List.of(object), () -> {
            jdbc.update("INSERT INTO physical_test_sources (source_id) VALUES (?)", ref.sourceId());
            return new PhysicalMediaReferenceService.ReferenceCreation<>("ignored", List.of(ref));
        }))).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_test_sources WHERE source_id = ?", Long.class, ref.sourceId())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE source_id = ?", Long.class, ref.sourceId())).isEqualTo(1L);
        assertThat(revision(object)).isEqualTo(1L);
    }

    @Test
    void caughtSourceCreationFailureStillRollsBackTheOuterTransaction() {
        var object = activeObject();
        var ref = reference(activeObject());
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> {
            try {
                references.createWithReferences(List.of(object), () -> {
                    jdbc.update("INSERT INTO physical_test_sources (source_id) VALUES (?)", ref.sourceId());
                    return new PhysicalMediaReferenceService.ReferenceCreation<>(null, List.of(ref));
                });
            } catch (IllegalArgumentException ignored) {
                // The transactional boundary must still prevent a partial commit.
            }
        })).isInstanceOf(org.springframework.transaction.UnexpectedRollbackException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_test_sources WHERE source_id = ?", Long.class, ref.sourceId())).isZero();
    }

    @Test
    void fencedObjectRejectsSourceCreationBeforeCallback() {
        var object = activeObject();
        transaction().executeWithoutResult(status -> fences.fenceUnreferencedTargets(List.of(object)));
        var invoked = new AtomicBoolean();
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> references.createWithReferences(List.of(object), () -> {
            invoked.set(true);
            return new PhysicalMediaReferenceService.ReferenceCreation<>("ignored", List.of(reference(object)));
        }))).isInstanceOf(IllegalStateException.class);
        assertThat(invoked).isFalse();
    }

    @Test
    void activeObjectWithUnknownOrFencedPurgeStateRejectsNewReferences() {
        var object = activeObject();
        for (String fence : List.of("UNKNOWN", "FENCED")) {
            jdbc.update("UPDATE physical_media_objects SET purge_fence_state = ? WHERE object_hash = ?", fence, object.digest());
            var ref = reference(object);
            assertThatThrownBy(() -> transaction().executeWithoutResult(status -> references.addAll(List.of(ref))))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ?",
                    Long.class, object.digest())).isZero();
        }
    }

    @Test
    void fenceRequiresAuditedObjectWithoutReferencesAndRejectsUnownedRetries() {
        var object = activeObject();
        var ref = reference(object);
        transaction().executeWithoutResult(status -> references.addAll(List.of(ref)));
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> fences.fenceUnreferencedTargets(List.of(object))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT purge_fence_state FROM physical_media_objects WHERE object_hash = ?",
                String.class, object.digest())).isEqualTo("CLEAR");

        var unused = activeObject();
        transaction().executeWithoutResult(status -> fences.fenceUnreferencedTargets(List.of(unused)));
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> fences.fenceUnreferencedTargets(List.of(unused))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT purge_fence_state FROM physical_media_objects WHERE object_hash = ?",
                String.class, unused.digest())).isEqualTo("FENCED");
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> references.addAll(List.of(reference(unused)))))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void unknownObjectCannotBeFencedOrAcceptAReference() {
        var object = new StorageObjectIdentity("synthetic-bucket", "unknown/" + UUID.randomUUID());
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> fences.fenceUnreferencedTargets(List.of(object))))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> references.addAll(List.of(reference(object)))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_objects WHERE object_hash = ?",
                Long.class, object.digest())).isZero();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"UNKNOWN", "FENCED"})
    void removingLastReferenceFromUnverifiedFenceKeepsObjectOnHold(String fence) {
        var object = activeObject();
        var ref = reference(object);
        transaction().executeWithoutResult(status -> references.addAll(List.of(ref)));
        jdbc.update("UPDATE physical_media_objects SET purge_fence_state = ? WHERE object_hash = ?", fence, object.digest());

        transaction().executeWithoutResult(status -> references.removeAll(List.of(ref)));

        assertThat(state(object)).isEqualTo("HOLD_UNVERIFIED");
        assertThat(jdbc.queryForObject("SELECT purge_fence_state FROM physical_media_objects WHERE object_hash = ?",
                String.class, object.digest())).isEqualTo(fence);
        assertThat(jdbc.queryForObject("SELECT deletion_requested FROM physical_media_objects WHERE object_hash = ?",
                Boolean.class, object.digest())).isTrue();
    }

    @Test
    void rolledBackFenceDoesNotPersistAndRefreshesPreviouslyLoadedObject() {
        var object = activeObject();
        transaction().executeWithoutResult(status -> {
            var loaded = entityManager.find(PhysicalMediaObject.class, object.digest());
            assertThat(loaded.getPurgeFenceState()).isEqualTo(PhysicalMediaObject.PurgeFenceState.CLEAR);
            fences.fenceUnreferencedTargets(List.of(object));
            assertThat(loaded.getPurgeFenceState()).isEqualTo(PhysicalMediaObject.PurgeFenceState.FENCED);
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT purge_fence_state FROM physical_media_objects WHERE object_hash = ?",
                String.class, object.digest())).isEqualTo("CLEAR");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void referenceAndPurgeFenceSerializeInBothOrders(boolean fenceFirst) throws Exception {
        var object = activeObject();
        var ref = reference(object);
        var locked = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> transaction().executeWithoutResult(status -> {
                if (fenceFirst) fences.fenceUnreferencedTargets(List.of(object));
                else createSourceAndReference(object, ref);
                locked.countDown();
                await(release);
            }));
            try {
                assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
                var second = executor.submit(() -> {
                    started.countDown();
                    transaction().executeWithoutResult(status -> {
                        if (fenceFirst) createSourceAndReference(object, ref);
                        else fences.fenceUnreferencedTargets(List.of(object));
                    });
                });
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> second.get(150, TimeUnit.MILLISECONDS))
                        .isInstanceOf(java.util.concurrent.TimeoutException.class);
                release.countDown();
                first.get(5, TimeUnit.SECONDS);
                assertThatThrownBy(() -> second.get(5, TimeUnit.SECONDS))
                        .isInstanceOf(java.util.concurrent.ExecutionException.class)
                        .hasCauseInstanceOf(IllegalStateException.class);
                assertThat(jdbc.queryForObject("SELECT purge_fence_state FROM physical_media_objects WHERE object_hash = ?",
                        String.class, object.digest())).isEqualTo(fenceFirst ? "FENCED" : "CLEAR");
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ? AND retired = ?",
                        Long.class, object.digest(), false)).isEqualTo(fenceFirst ? 0L : 1L);
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_test_sources WHERE source_id = ?",
                        Long.class, ref.sourceId())).isEqualTo(fenceFirst ? 0L : 1L);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void registrationRefreshesPreviouslyLoadedObjectRevision() {
        var object = activeObject();
        var ref = reference(object);
        transaction().executeWithoutResult(status -> {
            var loaded = entityManager.find(PhysicalMediaObject.class, object.digest());
            assertThat(loaded.getReferenceRevision()).isZero();
            references.addAll(List.of(ref));
            assertThat(loaded.getReferenceRevision()).isEqualTo(1L);
        });
    }

    @Test
    void reusedSourceIdWithNewGenerationKeepsBothReferencesDistinct() {
        var first = activeObject();
        var second = activeObject();
        var original = reference(first);
        var replacement = new PhysicalMediaReferenceService.Reference(original.sourceKind(), original.sourceId(),
                UUID.randomUUID(), second);
        transaction().executeWithoutResult(status -> references.addAll(List.of(original)));
        transaction().executeWithoutResult(status -> references.addAll(List.of(replacement)));

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE source_kind = ? AND source_id = ?",
                Integer.class, original.sourceKind(), original.sourceId())).isEqualTo(2);
        assertThat(revision(first)).isEqualTo(1L);
        assertThat(revision(second)).isEqualTo(1L);
    }

    @Test
    void replaceLastReferenceOnSameObjectInOneTransactionKeepsObjectActive() {
        var object = activeObject();
        var oldRef = reference(object);
        var newRef = new PhysicalMediaReferenceService.Reference(oldRef.sourceKind(), oldRef.sourceId(), UUID.randomUUID(), object);
        transaction().executeWithoutResult(status -> references.addAll(List.of(oldRef)));

        transaction().executeWithoutResult(status -> references.replaceAll(List.of(oldRef), List.of(newRef)));
        transaction().executeWithoutResult(status -> references.replaceAll(List.of(oldRef), List.of(newRef)));

        assertThat(state(object)).isEqualTo("ACTIVE");
        assertThat(revision(object)).isEqualTo(3L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ? AND retired = FALSE",
                Integer.class, object.digest())).isEqualTo(1);
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> references.addAll(List.of(oldRef))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("retired");
    }

    @Test
    void replaceReferenceAcrossObjectsRequestsDeletionOnlyForOldObject() {
        var oldObject = activeObject();
        var newObject = activeObject();
        var oldRef = reference(oldObject);
        var newRef = new PhysicalMediaReferenceService.Reference(oldRef.sourceKind(), oldRef.sourceId(), UUID.randomUUID(), newObject);
        transaction().executeWithoutResult(status -> references.addAll(List.of(oldRef)));

        transaction().executeWithoutResult(status -> references.replaceAll(List.of(oldRef), List.of(newRef)));
        transaction().executeWithoutResult(status -> references.replaceAll(List.of(oldRef), List.of(newRef)));

        assertThat(state(oldObject)).isEqualTo("HOLD_UNVERIFIED");
        assertThat(state(newObject)).isEqualTo("ACTIVE");
        assertThat(revision(oldObject)).isEqualTo(2L);
        assertThat(revision(newObject)).isEqualTo(1L);
    }

    @Test
    void replaceRollsBackNewReferenceWhenOldReferenceIsUnknown() {
        var object = activeObject();
        String suffix = UUID.randomUUID().toString();
        var oldRef = new PhysicalMediaReferenceService.Reference("POST_IMAGE", "z-" + suffix, UUID.randomUUID(), object);
        var newRef = new PhysicalMediaReferenceService.Reference("POST_IMAGE", "a-" + suffix, UUID.randomUUID(), object);

        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> references.replaceAll(List.of(oldRef), List.of(newRef))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("not registered");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ?", Integer.class, object.digest())).isZero();
        assertThat(revision(object)).isZero();
        assertThat(state(object)).isEqualTo("ACTIVE");
    }

    @Test
    void caughtReplacementFailureRollsBackEarlierRetirement() {
        var object = activeObject();
        var other = activeObject();
        String suffix = UUID.randomUUID().toString();
        var oldRef = new PhysicalMediaReferenceService.Reference("POST_IMAGE", "a-" + suffix, UUID.randomUUID(), object);
        var bound = new PhysicalMediaReferenceService.Reference("POST_IMAGE", "z-" + suffix, UUID.randomUUID(), other);
        var rebound = new PhysicalMediaReferenceService.Reference(bound.sourceKind(), bound.sourceId(), bound.sourceGeneration(), object);
        transaction().executeWithoutResult(status -> references.addAll(List.of(oldRef, bound)));

        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> {
            try {
                references.replaceAll(List.of(oldRef), List.of(rebound));
            } catch (IllegalStateException expected) {
                assertThat(expected).hasMessageContaining("already bound");
            }
        })).isInstanceOf(org.springframework.transaction.UnexpectedRollbackException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ? AND retired = FALSE",
                Integer.class, object.digest())).isEqualTo(1);
        assertThat(revision(object)).isEqualTo(1L);
        assertThat(state(object)).isEqualTo("ACTIVE");
        assertThat(revision(other)).isEqualTo(1L);
        assertThat(state(other)).isEqualTo("ACTIVE");
    }

    @Test
    void replaceRejectsSameGenerationOnBothSidesWithoutChangingReferences() {
        var object = activeObject();
        var ref = reference(object);
        transaction().executeWithoutResult(status -> references.addAll(List.of(ref)));
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> references.replaceAll(List.of(ref), List.of(ref))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(revision(object)).isEqualTo(1L);
        assertThat(state(object)).isEqualTo("ACTIVE");
    }

    @Test
    void competingAdditionWaitsForSameObjectReplacementAndBothReferencesSurvive() throws Exception {
        var object = activeObject();
        var oldRef = reference(object);
        var replacement = reference(object);
        var concurrentRef = reference(object);
        transaction().executeWithoutResult(status -> references.addAll(List.of(oldRef)));
        var replaced = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var firstSession = new AtomicLong();
        var secondSession = new AtomicLong();
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> transaction().execute(status -> {
                firstSession.set(sessionId());
                references.replaceAll(List.of(oldRef), List.of(replacement));
                replaced.countDown();
                await(release);
                return null;
            }));
            assertThat(replaced.await(10, TimeUnit.SECONDS)).isTrue();
            var second = workers.submit(() -> transaction().execute(status -> {
                secondSession.set(sessionId());
                started.countDown();
                references.addAll(List.of(concurrentRef));
                return null;
            }));
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            awaitBlockedBy(secondSession.get(), firstSession.get());
            release.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
            assertThat(state(object)).isEqualTo("ACTIVE");
            assertThat(revision(object)).isEqualTo(4L);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ? AND retired = FALSE",
                    Integer.class, object.digest())).isEqualTo(2);
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void staleGenerationRemovalCannotRemoveReplacementAndLastRemovalRequestsDeletion() {
        var object = activeObject();
        var oldRef = reference(object);
        var newRef = new PhysicalMediaReferenceService.Reference(oldRef.sourceKind(), oldRef.sourceId(), UUID.randomUUID(), object);
        transaction().executeWithoutResult(status -> references.addAll(List.of(oldRef, newRef)));
        transaction().executeWithoutResult(status -> references.removeAll(List.of(oldRef)));
        transaction().executeWithoutResult(status -> references.removeAll(List.of(oldRef)));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ? AND retired = FALSE", Integer.class, object.digest())).isEqualTo(1);
        assertThat(revision(object)).isEqualTo(3L);
        assertThat(state(object)).isEqualTo("ACTIVE");

        transaction().executeWithoutResult(status -> references.removeAll(List.of(newRef)));
        assertThat(revision(object)).isEqualTo(4L);
        assertThat(state(object)).isEqualTo("HOLD_UNVERIFIED");
        assertThat(jdbc.queryForObject("SELECT purge_fence_state FROM physical_media_objects WHERE object_hash = ?",
                String.class, object.digest())).isEqualTo("CLEAR");
        assertThat(jdbc.queryForObject("SELECT deletion_requested FROM physical_media_objects WHERE object_hash = ?",
                Boolean.class, object.digest())).isTrue();
    }

    @Test
    void removalOfUnknownGenerationFailsInsteadOfPretendingItWasRetired() {
        var object = activeObject();
        var ref = reference(object);
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> references.removeAll(List.of(ref))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("not registered");
        assertThat(revision(object)).isZero();
        assertThat(state(object)).isEqualTo("ACTIVE");
    }

    @Test
    void retiredGenerationCannotBeReaddedEvenWhileAnotherReferenceKeepsObjectActive() {
        var object = activeObject();
        var removed = reference(object);
        var survivor = reference(object);
        transaction().executeWithoutResult(status -> references.addAll(List.of(removed, survivor)));
        transaction().executeWithoutResult(status -> references.removeAll(List.of(removed)));

        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> references.addAll(List.of(removed))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("retired");
        assertThat(state(object)).isEqualTo("ACTIVE");
        assertThat(revision(object)).isEqualTo(3L);
    }

    @Test
    void lastRemovalFromUnverifiedObjectRemainsOnHold() {
        var object = activeObject();
        var ref = reference(object);
        jdbc.update("UPDATE physical_media_objects SET state = 'HOLD_UNVERIFIED', audit_generation = 0 WHERE object_hash = ?", object.digest());
        jdbc.update("INSERT INTO physical_media_refs (source_kind, source_id, source_generation, object_hash) VALUES (?, ?, ?, ?)",
                ref.sourceKind(), ref.sourceId(), ref.sourceGeneration().toString(), object.digest());

        transaction().executeWithoutResult(status -> references.removeAll(List.of(ref)));
        assertThat(state(object)).isEqualTo("HOLD_UNVERIFIED");
        assertThat(revision(object)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT deletion_requested FROM physical_media_objects WHERE object_hash = ?",
                Boolean.class, object.digest())).isTrue();
    }

    @Test
    void mismatchedExpectedObjectCannotRemoveSource() {
        var first = activeObject();
        var other = activeObject();
        var original = reference(first);
        var wrongObject = new PhysicalMediaReferenceService.Reference(original.sourceKind(), original.sourceId(),
                original.sourceGeneration(), other);
        transaction().executeWithoutResult(status -> references.addAll(List.of(original)));

        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> references.removeAll(List.of(wrongObject))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("another object");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ?",
                Integer.class, first.digest())).isEqualTo(1);
        assertThat(revision(first)).isEqualTo(1L);
        assertThat(revision(other)).isZero();
    }

    @Test
    void removalBatchRollsBackEarlierRemovalWhenRevisionCannotAdvance() {
        var first = activeObject();
        var second = activeObject();
        String suffix = UUID.randomUUID().toString();
        var firstRef = new PhysicalMediaReferenceService.Reference("POST_IMAGE", "a-" + suffix, UUID.randomUUID(), first);
        var secondRef = new PhysicalMediaReferenceService.Reference("POST_IMAGE", "z-" + suffix, UUID.randomUUID(), second);
        transaction().executeWithoutResult(status -> references.addAll(List.of(firstRef, secondRef)));
        jdbc.update("UPDATE physical_media_objects SET reference_revision = ? WHERE object_hash = ?", Long.MAX_VALUE, second.digest());

        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> references.removeAll(List.of(secondRef, firstRef))))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("revision");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE retired = FALSE AND object_hash IN (?, ?)",
                Integer.class, first.digest(), second.digest())).isEqualTo(2);
        assertThat(revision(first)).isEqualTo(1L);
        assertThat(state(first)).isEqualTo("ACTIVE");
        assertThat(revision(second)).isEqualTo(Long.MAX_VALUE);
        assertThat(state(second)).isEqualTo("ACTIVE");
    }

    @Test
    void requiresAnExistingTransaction() {
        assertThatThrownBy(() -> references.addAll(List.of()))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
    }

    @Test
    void caughtBindingFailureStillRollsBackEarlierBatchInsert() {
        var first = activeObject();
        var second = activeObject();
        String suffix = UUID.randomUUID().toString();
        var original = new PhysicalMediaReferenceService.Reference("POST_IMAGE", "z-" + suffix,
                UUID.randomUUID(), first);
        var fresh = new PhysicalMediaReferenceService.Reference("POST_IMAGE", "a-" + suffix,
                UUID.randomUUID(), second);
        var rebound = new PhysicalMediaReferenceService.Reference(original.sourceKind(), original.sourceId(),
                original.sourceGeneration(), second);
        transaction().executeWithoutResult(status -> references.addAll(List.of(original)));

        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> {
            try {
                references.addAll(List.of(fresh, rebound));
            } catch (IllegalStateException expected) {
                assertThat(expected).hasMessageContaining("already bound");
            }
        })).isInstanceOf(org.springframework.transaction.UnexpectedRollbackException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE source_kind = ? AND source_id = ?",
                Integer.class, fresh.sourceKind(), fresh.sourceId())).isZero();
        assertThat(revision(second)).isZero();
    }

    @Test
    void sourceCannotBeReboundAndFailedBatchRollsBack() {
        var first = activeObject();
        var second = activeObject();
        String suffix = UUID.randomUUID().toString();
        var original = new PhysicalMediaReferenceService.Reference("POST_IMAGE", "z-" + suffix,
                UUID.randomUUID(), first);
        transaction().executeWithoutResult(status -> references.addAll(List.of(original)));
        var fresh = new PhysicalMediaReferenceService.Reference("POST_IMAGE", "a-" + suffix,
                UUID.randomUUID(), second);
        var rebound = new PhysicalMediaReferenceService.Reference(original.sourceKind(), original.sourceId(),
                original.sourceGeneration(), second);
        assertThatThrownBy(() -> transaction().executeWithoutResult(status -> references.addAll(List.of(fresh, rebound))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE source_kind = ? AND source_id = ?",
                Integer.class, fresh.sourceKind(), fresh.sourceId())).isZero();
        assertThat(revision(second)).isZero();
    }

    @Test
    void concurrentMixedReplacementsOnDifferentObjectsRollBackLosingRetirement() throws Exception {
        var firstObject = activeObject();
        var secondObject = activeObjectOnDifferentStripe(firstObject);
        String suffix = UUID.randomUUID().toString();
        var firstOld = new PhysicalMediaReferenceService.Reference("POST_IMAGE", "a-" + suffix, UUID.randomUUID(), firstObject);
        var secondOld = new PhysicalMediaReferenceService.Reference("POST_IMAGE", "b-" + suffix, UUID.randomUUID(), secondObject);
        var generation = UUID.randomUUID();
        var firstNew = new PhysicalMediaReferenceService.Reference("POST_IMAGE", "z-" + suffix, generation, firstObject);
        var secondNew = new PhysicalMediaReferenceService.Reference("POST_IMAGE", "z-" + suffix, generation, secondObject);
        transaction().executeWithoutResult(status -> references.addAll(List.of(firstOld, secondOld)));
        var inserted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var competingInsert = new CountDownLatch(1);
        var gatedJdbc = new JdbcTemplate(jdbc.getDataSource()) {
            @Override
            public int update(String sql, Object... args) {
                int updated = super.update(sql, args);
                if (sql.startsWith("INSERT INTO physical_media_refs")) {
                    inserted.countDown();
                    await(release);
                }
                return updated;
            }
        };
        var observingJdbc = new JdbcTemplate(jdbc.getDataSource()) {
            @Override
            public int update(String sql, Object... args) {
                if (sql.startsWith("INSERT INTO physical_media_refs")) competingInsert.countDown();
                return super.update(sql, args);
            }
        };
        var firstService = new PhysicalMediaReferenceService(registry, gatedJdbc, entityManager);
        var secondService = new PhysicalMediaReferenceService(registry, observingJdbc, entityManager);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> transaction().execute(status -> {
                firstService.replaceAll(List.of(firstOld), List.of(firstNew));
                return null;
            }));
            assertThat(inserted.await(10, TimeUnit.SECONDS)).isTrue();
            var second = workers.submit(() -> transaction().execute(status -> {
                secondService.replaceAll(List.of(secondOld), List.of(secondNew));
                return null;
            }));
            assertThat(competingInsert.await(10, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            first.get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> second.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class);
            assertThat(revision(firstObject)).isEqualTo(3L);
            assertThat(revision(secondObject)).isEqualTo(1L);
            assertThat(state(firstObject)).isEqualTo("ACTIVE");
            assertThat(state(secondObject)).isEqualTo("ACTIVE");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ? AND retired = FALSE",
                    Integer.class, secondObject.digest())).isEqualTo(1);
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void reverseOrderedBatchesUseSameSourceOrderAcrossDifferentObjects() throws Exception {
        var firstObject = activeObject();
        var secondObject = activeObjectOnDifferentStripe(firstObject);
        String suffix = UUID.randomUUID().toString();
        String firstId = "a-" + suffix;
        String secondId = "z-" + suffix;
        UUID firstGeneration = UUID.randomUUID();
        UUID secondGeneration = UUID.randomUUID();
        var firstBatch = List.of(
                new PhysicalMediaReferenceService.Reference("POST_IMAGE", firstId, firstGeneration, firstObject),
                new PhysicalMediaReferenceService.Reference("POST_IMAGE", secondId, secondGeneration, firstObject));
        var reversedBatch = List.of(
                new PhysicalMediaReferenceService.Reference("POST_IMAGE", secondId, secondGeneration, secondObject),
                new PhysicalMediaReferenceService.Reference("POST_IMAGE", firstId, firstGeneration, secondObject));
        var inserted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var secondInsert = new CountDownLatch(1);
        var secondFirstSource = new AtomicReference<String>();
        var gateUsed = new AtomicBoolean();
        var gatedJdbc = new JdbcTemplate(jdbc.getDataSource()) {
            @Override
            public int update(String sql, Object... args) {
                int updated = super.update(sql, args);
                if (sql.startsWith("INSERT INTO physical_media_refs") && gateUsed.compareAndSet(false, true)) {
                    inserted.countDown();
                    await(release);
                }
                return updated;
            }
        };
        var gatedReferences = new PhysicalMediaReferenceService(registry, gatedJdbc, entityManager);
        var observingJdbc = new JdbcTemplate(jdbc.getDataSource()) {
            @Override
            public int update(String sql, Object... args) {
                if (sql.startsWith("INSERT INTO physical_media_refs") && secondFirstSource.compareAndSet(null, (String) args[1])) {
                    secondInsert.countDown();
                }
                return super.update(sql, args);
            }
        };
        var observingReferences = new PhysicalMediaReferenceService(registry, observingJdbc, entityManager);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> transaction().execute(status -> {
                gatedReferences.addAll(firstBatch);
                return null;
            }));
            assertThat(inserted.await(10, TimeUnit.SECONDS)).isTrue();
            var second = workers.submit(() -> transaction().execute(status -> {
                observingReferences.addAll(reversedBatch);
                return null;
            }));
            assertThat(secondInsert.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(secondFirstSource.get()).isEqualTo(firstId);
            release.countDown();
            first.get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> second.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(java.util.concurrent.ExecutionException.class);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE source_kind = 'POST_IMAGE' AND source_id IN (?, ?)",
                    Integer.class, firstId, secondId)).isEqualTo(2);
            assertThat(revision(firstObject)).isEqualTo(2L);
            assertThat(revision(secondObject)).isZero();
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void registrationWaitsForDeletionTransitionAndRejectsPendingObject() throws Exception {
        var object = activeObject();
        var ref = reference(object);
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var firstSession = new AtomicLong();
        var secondSession = new AtomicLong();
        var workers = Executors.newFixedThreadPool(2);
        try {
            var deletion = workers.submit(() -> transaction().execute(status -> {
                firstSession.set(sessionId());
                registry.lockOrRegisterAll(List.of(object));
                jdbc.update("UPDATE physical_media_objects SET state = 'DELETE_PENDING', deletion_requested = ? WHERE object_hash = ?",
                        true, object.digest());
                held.countDown();
                await(release);
                return null;
            }));
            assertThat(held.await(10, TimeUnit.SECONDS)).isTrue();
            var adding = workers.submit(() -> transaction().execute(status -> {
                secondSession.set(sessionId());
                started.countDown();
                references.addAll(List.of(ref));
                return null;
            }));
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            awaitBlockedBy(secondSession.get(), firstSession.get());
            release.countDown();
            deletion.get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> adding.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE source_kind = ? AND source_id = ?",
                    Integer.class, ref.sourceKind(), ref.sourceId())).isZero();
            assertThat(revision(object)).isZero();
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void newReferenceWaitsForLastRemovalAndCannotRevivePendingObject() throws Exception {
        var object = activeObject();
        var oldRef = reference(object);
        var newRef = reference(object);
        transaction().executeWithoutResult(status -> references.addAll(List.of(oldRef)));
        var removed = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var firstSession = new AtomicLong();
        var secondSession = new AtomicLong();
        var workers = Executors.newFixedThreadPool(2);
        try {
            var removing = workers.submit(() -> transaction().execute(status -> {
                firstSession.set(sessionId());
                references.removeAll(List.of(oldRef));
                removed.countDown();
                await(release);
                return null;
            }));
            assertThat(removed.await(10, TimeUnit.SECONDS)).isTrue();
            var adding = workers.submit(() -> transaction().execute(status -> {
                secondSession.set(sessionId());
                started.countDown();
                references.addAll(List.of(newRef));
                return null;
            }));
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            awaitBlockedBy(secondSession.get(), firstSession.get());
            release.countDown();
            removing.get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> adding.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            assertThat(state(object)).isEqualTo("HOLD_UNVERIFIED");
            assertThat(revision(object)).isEqualTo(2L);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM physical_media_refs WHERE object_hash = ? AND retired = FALSE",
                    Integer.class, object.digest())).isZero();
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    private StorageObjectIdentity activeObject() {
        var object = new StorageObjectIdentity("synthetic-bucket", "synthetic/" + UUID.randomUUID());
        jdbc.update("""
                INSERT INTO physical_media_objects (object_hash, physical_bucket, object_key, state, purge_fence_state, audit_generation,
                    reference_revision, claim_generation, deletion_requested, first_absence_generation, attempt_count,
                    created_at, updated_at) VALUES (?, ?, ?, 'ACTIVE', 'CLEAR', 1, 0, 0, ?, 0, 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, object.digest(), object.bucket(), object.key(), false);
        return object;
    }

    private void createSourceAndReference(StorageObjectIdentity object, PhysicalMediaReferenceService.Reference ref) {
        references.createWithReferences(List.of(object), () -> {
            jdbc.update("INSERT INTO physical_test_sources (source_id) VALUES (?)", ref.sourceId());
            return new PhysicalMediaReferenceService.ReferenceCreation<>(null, List.of(ref));
        });
    }

    private StorageObjectIdentity activeObjectOnDifferentStripe(StorageObjectIdentity other) {
        int otherStripe = Integer.parseInt(other.digest().substring(0, 2), 16) % 64;
        for (int attempt = 0; attempt < 100; attempt++) {
            var candidate = activeObject();
            if (Integer.parseInt(candidate.digest().substring(0, 2), 16) % 64 != otherStripe) return candidate;
        }
        throw new IllegalStateException("Could not construct a different lock stripe");
    }

    private PhysicalMediaReferenceService.Reference reference(StorageObjectIdentity object) {
        return new PhysicalMediaReferenceService.Reference("POST_IMAGE", UUID.randomUUID().toString(), UUID.randomUUID(), object);
    }

    private long revision(StorageObjectIdentity object) {
        return jdbc.queryForObject("SELECT reference_revision FROM physical_media_objects WHERE object_hash = ?", Long.class, object.digest());
    }

    private String state(StorageObjectIdentity object) {
        return jdbc.queryForObject("SELECT state FROM physical_media_objects WHERE object_hash = ?", String.class, object.digest());
    }

    private long sessionId() {
        return ((Number) entityManager.createNativeQuery("SELECT SESSION_ID()").getSingleResult()).longValue();
    }

    private TransactionTemplate transaction() {
        return new TransactionTemplate(transactions);
    }

    private void awaitBlockedBy(long session, long expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Long blocker = null;
        while (System.nanoTime() < deadline) {
            blocker = jdbc.query("SELECT BLOCKER_ID FROM INFORMATION_SCHEMA.SESSIONS WHERE SESSION_ID = ?", rs -> {
                if (!rs.next()) return null;
                Number value = (Number) rs.getObject(1);
                return value == null ? null : value.longValue();
            }, session);
            if (blocker != null && blocker == expected) return;
            Thread.sleep(10);
        }
        assertThat(blocker).isEqualTo(expected);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("test lock timeout");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
