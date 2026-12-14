package com.example.mate.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.mate.entity.Party;
import com.example.mate.entity.PartyApplication;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.test.context.TestPropertySource;

@DataJpaTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:party_application_pagination;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.show_sql=false"
})
class PartyApplicationPaginationIntegrationTest {

    @Autowired
    private PartyApplicationRepository repository;

    @Test
    void applicationListsUseStablePagesAndKeepExactFilteredTotals() {
        PartyApplication pendingOne = save(77L, 10L, false, false);
        PartyApplication approvedOne = save(77L, 10L, true, false);
        PartyApplication rejected = save(77L, 20L, false, true);
        PartyApplication pendingTwo = save(77L, 20L, false, false);
        PartyApplication approvedTwo = save(77L, 30L, true, false);
        PageRequest firstPage = PageRequest.of(0, 2, Sort.by(Sort.Order.desc("id")));

        Page<PartyApplication> allFirstPage = repository.findByPartyId(77L, firstPage);
        Page<PartyApplication> allSecondPage = repository.findByPartyId(
                77L,
                PageRequest.of(1, 2, Sort.by(Sort.Order.desc("id"))));
        Page<PartyApplication> pendingPage = repository.findByPartyIdAndIsApprovedFalseAndIsRejectedFalse(
                77L, firstPage);
        Page<PartyApplication> approvedPage = repository.findByPartyIdAndIsApprovedTrue(77L, firstPage);
        Page<PartyApplication> rejectedPage = repository.findByPartyIdAndIsRejectedTrue(77L, firstPage);
        Page<PartyApplication> applicantPage = repository.findByApplicantId(10L, firstPage);

        assertThat(allFirstPage.getContent()).extracting(PartyApplication::getId)
                .containsExactly(approvedTwo.getId(), pendingTwo.getId());
        assertThat(allFirstPage.getTotalElements()).isEqualTo(5);
        assertThat(allFirstPage.getTotalPages()).isEqualTo(3);
        assertThat(allFirstPage.hasNext()).isTrue();
        assertThat(allSecondPage.getContent()).extracting(PartyApplication::getId)
                .containsExactly(rejected.getId(), approvedOne.getId());
        assertThat(pendingPage.getContent()).extracting(PartyApplication::getId)
                .containsExactly(pendingTwo.getId(), pendingOne.getId());
        assertThat(pendingPage.getTotalElements()).isEqualTo(2);
        assertThat(approvedPage.getContent()).extracting(PartyApplication::getId)
                .containsExactly(approvedTwo.getId(), approvedOne.getId());
        assertThat(approvedPage.getTotalElements()).isEqualTo(2);
        assertThat(rejectedPage.getContent()).extracting(PartyApplication::getId)
                .containsExactly(rejected.getId());
        assertThat(rejectedPage.getTotalElements()).isEqualTo(1);
        assertThat(applicantPage.getContent()).extracting(PartyApplication::getId)
                .containsExactly(approvedOne.getId(), pendingOne.getId());
        assertThat(applicantPage.getTotalElements()).isEqualTo(2);
    }

    private PartyApplication save(Long partyId, Long applicantId, boolean approved, boolean rejected) {
        return repository.saveAndFlush(PartyApplication.builder()
                .partyId(partyId)
                .applicantId(applicantId)
                .applicantName("Applicant " + applicantId)
                .applicantBadge(Party.BadgeType.NEW)
                .applicantRating(4.5)
                .message("pagination fixture")
                .depositAmount(0)
                .paymentType(PartyApplication.PaymentType.DEPOSIT)
                .isPaid(false)
                .isApproved(approved)
                .isRejected(rejected)
                .build());
    }
}
