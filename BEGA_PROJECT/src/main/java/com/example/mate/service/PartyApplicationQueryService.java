package com.example.mate.service;

import com.example.auth.service.UserService;
import com.example.common.exception.BadRequestBusinessException;
import com.example.mate.dto.PartyApplicationDTO;
import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import com.example.mate.exception.PartyApplicationNotFoundException;
import com.example.mate.exception.PartyNotFoundException;
import com.example.mate.repository.PartyApplicationRepository;
import com.example.mate.repository.PartyRepository;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 파티 신청 목록·단건 조회, 페이지네이션 경계 검증, 호스트 소유권 확인 및 응답 DTO 변환을 담당한다.
 */
@Service
@RequiredArgsConstructor
public class PartyApplicationQueryService {

    private final PartyApplicationRepository applicationRepository;
    private final PartyRepository partyRepository;
    private final UserService userService;
    private final PaymentTransactionService paymentTransactionService;

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getApplicationsByPartyId(
            Long partyId, Long requesterId, Pageable pageable) {
        Party party = requireHostedParty(partyId, requesterId);
        Page<PartyApplication> applications = applicationRepository.findByPartyId(
                party.getId(), requireBoundedPageable(pageable));
        return toPageResponse(applications, true);
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.Response getMyApplicationByPartyId(Long partyId, Long applicantId) {
        PartyApplicationDTO.Response response = applicationRepository.findByPartyIdAndApplicantId(partyId, applicantId)
                .map(this::toResponse)
                .orElse(null);
        paymentTransactionService.enrichResponse(response);
        return response;
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getApplicationsByApplicantId(Long applicantId, Pageable pageable) {
        return toPageResponse(applicationRepository.findByApplicantId(
                applicantId, requireBoundedPageable(pageable)), false);
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getPendingApplications(
            Long partyId, Long hostId, Pageable pageable) {
        Party party = requireHostedParty(partyId, hostId);
        return toPageResponse(applicationRepository.findByPartyIdAndIsApprovedFalseAndIsRejectedFalse(
                party.getId(), requireBoundedPageable(pageable)), false);
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getApprovedApplications(
            Long partyId, Long hostId, Pageable pageable) {
        Party party = requireHostedParty(partyId, hostId);
        return toPageResponse(applicationRepository.findByPartyIdAndIsApprovedTrue(
                party.getId(), requireBoundedPageable(pageable)), false);
    }

    @Transactional(readOnly = true)
    public PartyApplicationDTO.PageResponse getRejectedApplications(
            Long partyId, Long hostId, Pageable pageable) {
        Party party = requireHostedParty(partyId, hostId);
        return toPageResponse(applicationRepository.findByPartyIdAndIsRejectedTrue(
                party.getId(), requireBoundedPageable(pageable)), false);
    }

    @Transactional(readOnly = true)
    public PartyApplication getApplicationEntity(Long applicationId) {
        // Trusted internal use only. User-facing flows must use owner-scoped helpers.
        return Objects.requireNonNull(applicationRepository.findById(Objects.requireNonNull(applicationId))
                .orElseThrow(() -> new PartyApplicationNotFoundException(applicationId)));
    }

    Pageable defaultApplicationPageable() {
        return PageRequest.of(0, 30, Sort.by(Sort.Order.desc("id")));
    }

    PartyApplicationDTO.Response toResponse(PartyApplication application) {
        PartyApplicationDTO.Response response = Objects.requireNonNull(PartyApplicationDTO.Response.from(application));
        if (application.getApplicantId() != null) {
            response.setApplicantHandle(resolveUserHandle(application.getApplicantId()));
        }
        return response;
    }

    private Party requireHostedParty(Long partyId, Long hostId) {
        return partyRepository.findByIdAndHostId(Objects.requireNonNull(partyId), hostId)
                .orElseThrow(() -> new PartyNotFoundException(partyId));
    }

    private Pageable requireBoundedPageable(Pageable pageable) {
        if (pageable == null || pageable.isUnpaged()
                || pageable.getPageNumber() < 0
                || pageable.getPageSize() < 1
                || pageable.getPageSize() > 100) {
            throw new BadRequestBusinessException("INVALID_APPLICATION_PAGE", "page는 0 이상, size는 1~100 범위여야 합니다.");
        }
        return PageRequest.of(
                pageable.getPageNumber(),
                pageable.getPageSize(),
                Sort.by(Sort.Order.desc("id")));
    }

    private PartyApplicationDTO.PageResponse toPageResponse(
            Page<PartyApplication> applicationPage,
            boolean enrichPayments) {
        List<PartyApplicationDTO.Response> responses = applicationPage.getContent().stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
        if (enrichPayments) {
            paymentTransactionService.enrichResponses(responses);
        }
        return PartyApplicationDTO.PageResponse.builder()
                .content(responses)
                .number(applicationPage.getNumber())
                .size(applicationPage.getSize())
                .totalElements(applicationPage.getTotalElements())
                .totalPages(applicationPage.getTotalPages())
                .last(applicationPage.isLast())
                .build();
    }

    private String resolveUserHandle(Long userId) {
        if (userId == null) {
            return null;
        }
        return userService.findUserById(userId).getHandle();
    }
}
