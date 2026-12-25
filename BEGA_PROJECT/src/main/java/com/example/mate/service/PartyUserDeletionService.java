package com.example.mate.service;

import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import com.example.notification.entity.Notification;
import com.example.notification.service.NotificationService;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 회원 탈퇴 시 호스트 파티 취소, 참여자 신청 정리 및 관련 알림 발송을 담당한다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PartyUserDeletionService {

    private final PartyRepository partyRepository;
    private final PartyApplicationRepository applicationRepository;
    private final NotificationService notificationService;

    /**
     * 사용자 계정 삭제 시 cascade cleanup 처리
     *
     * 호스트인 경우:
     * - 활성(PENDING/MATCHED/SELLING) 파티를 FAILED로 변경
     * - 결제 신청은 환불 재시도를 위해 거절 상태로 보존
     *
     * 참여자인 경우:
     * - 활성 파티의 승인 신청은 currentParticipants 감소 후 호스트에게 알림
     * - 활성 파티의 결제 신청은 환불 재시도를 위해 보존하고 종료 파티 이력은 유지
     *
     * @param userId 삭제될 사용자 ID
     */
    @Transactional
    public void handleUserDeletion(Long userId) {
        log.info("사용자 삭제로 인한 메이트 cascade cleanup 시작: userId={}", userId);

        // 1. 호스트로 생성한 활성 파티 처리
        List<Party.PartyStatus> activeStatuses = List.of(
                Party.PartyStatus.PENDING,
                Party.PartyStatus.MATCHED,
                Party.PartyStatus.SELLING);
        List<Party> hostedParties = partyRepository.findByHostIdAndStatusIn(userId, activeStatuses);
        List<PartyApplication> applicationsSnapshot = applicationRepository.findByApplicantId(userId);

        List<Long> relatedPartyIds = Stream.concat(
                        hostedParties.stream().map(Party::getId),
                        applicationsSnapshot.stream().map(PartyApplication::getPartyId))
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .toList();
        Map<Long, Party> lockedParties = new HashMap<>();
        for (Long partyId : relatedPartyIds) {
            partyRepository.findByIdForUpdate(partyId)
                    .ifPresent(party -> lockedParties.put(partyId, party));
        }
        List<PartyApplication> applicationsAsParticipant = applicationRepository.findByApplicantId(userId);

        for (Party candidate : hostedParties) {
            Party party = lockedParties.get(candidate.getId());
            if (party == null || !userId.equals(party.getHostId()) || !activeStatuses.contains(party.getStatus())) {
                continue;
            }
            log.info("호스트 파티 취소 처리: partyId={}, status={}", party.getId(), party.getStatus());

            // 파티 상태를 FAILED로 변경
            party.setStatus(Party.PartyStatus.FAILED);
            partyRepository.save(party);

            // 승인된 신청자들은 상태 변경 전에 알림 대상으로 고정
            List<PartyApplication> approvedApplications = applicationRepository
                    .findByPartyIdAndIsApprovedTrue(party.getId());
            List<PartyApplication> paidApplications = applicationRepository.findByPartyId(party.getId()).stream()
                    .filter(application -> Boolean.TRUE.equals(application.getIsPaid()))
                    .sorted(Comparator.comparing(PartyApplication::getId))
                    .toList();
            for (PartyApplication candidateApplication : paidApplications) {
                PartyApplication application = applicationRepository.findByIdAndApplicantIdForUpdate(
                                candidateApplication.getId(), candidateApplication.getApplicantId())
                        .orElse(null);
                if (application == null || !party.getId().equals(application.getPartyId())) {
                    continue;
                }
                application.setIsApproved(false);
                application.setIsRejected(true);
                application.setRejectedAt(Instant.now());
                applicationRepository.save(application);
            }

            for (PartyApplication application : approvedApplications) {
                try {
                    notificationService.createNotification(
                            application.getApplicantId(),
                            Notification.NotificationType.PARTY_CANCELLED_HOST_DELETED,
                            "파티가 취소되었습니다",
                            "호스트가 계정을 삭제하여 파티가 자동으로 취소되었습니다. (경기: " +
                                    party.getGameDate() + " " + party.getStadium() + ")",
                            party.getId());
                    log.info("파티 취소 알림 발송: applicantId={}, partyId={}",
                            application.getApplicantId(), party.getId());
                } catch (Exception e) {
                    log.error("파티 취소 알림 발송 실패: applicantId={}, error={}",
                            application.getApplicantId(), e.getMessage());
                }
            }
        }

        // 2. 참여자로 만든 활성 파티 신청 처리
        for (PartyApplication candidate : applicationsAsParticipant.stream()
                .sorted(Comparator.comparing(PartyApplication::getPartyId)
                        .thenComparing(PartyApplication::getId))
                .toList()) {
            try {
                Long partyId = candidate.getPartyId();
                Long applicationId = candidate.getId();
                Party party = lockedParties.get(partyId);

                if (party == null) {
                    log.warn("파티를 찾을 수 없음: partyId={}", partyId);
                    continue;
                }
                if (userId.equals(party.getHostId()) || !activeStatuses.contains(party.getStatus())) {
                    continue;
                }

                PartyApplication application = applicationRepository
                        .findByIdAndApplicantIdForUpdate(applicationId, userId)
                        .orElse(null);

                if (application == null
                        || !partyId.equals(application.getPartyId())) {
                    continue;
                }

                boolean approved = Boolean.TRUE.equals(application.getIsApproved())
                        && !Boolean.TRUE.equals(application.getIsRejected());
                if (approved) {
                    log.info("참여자 신청 취소 처리: partyId={}, applicantId={}",
                            party.getId(), userId);

                    // currentParticipants 감소
                    if (party.getCurrentParticipants() > 1) {
                        party.setCurrentParticipants(party.getCurrentParticipants() - 1);

                        // MATCHED 상태였다면 다시 PENDING으로 변경
                        if (party.getStatus() == Party.PartyStatus.MATCHED) {
                            party.setStatus(Party.PartyStatus.PENDING);
                        }

                        partyRepository.save(party);
                    }

                    // 호스트에게 알림 발송
                    try {
                        notificationService.createNotification(
                                party.getHostId(),
                                Notification.NotificationType.PARTY_PARTICIPANT_LEFT,
                                "참여자가 탈퇴했습니다",
                                "참여자가 파티에서 탈퇴했습니다. (현재 인원: " +
                                        party.getCurrentParticipants() + "/" + party.getMaxParticipants() + ")",
                                party.getId());
                        log.info("참여자 탈퇴 알림 발송: hostId={}, partyId={}",
                                party.getHostId(), party.getId());
                    } catch (Exception e) {
                        log.error("참여자 탈퇴 알림 발송 실패: hostId={}, error={}",
                                party.getHostId(), e.getMessage());
                    }
                }

                preservePaidApplicationForRefundOrDelete(application);

            } catch (RuntimeException e) {
                log.error("참여자 신청 처리 중 오류: applicationId={}, error={}",
                        candidate.getId(), e.getMessage());
                throw e;
            }
        }

        log.info("사용자 삭제로 인한 메이트 cascade cleanup 완료: userId={}, " +
                "취소된 호스트 파티={}, 취소된 참여 신청={}",
                userId, hostedParties.size(), applicationsAsParticipant.size());
    }

    private void preservePaidApplicationForRefundOrDelete(PartyApplication application) {
        if (!Boolean.TRUE.equals(application.getIsPaid())) {
            applicationRepository.delete(application);
            return;
        }
        application.setIsApproved(false);
        application.setIsRejected(true);
        application.setRejectedAt(Instant.now());
        applicationRepository.save(application);
    }
}
