package com.example.kbo.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.kbo.dto.TicketInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class TicketAutoFillEnricherTest {

    @Test
    void enrichPopulatesAutoFilledFieldsAndClampsConfidence() {
        TicketInfo info = TicketInfo.builder()
                .date("2026-07-11")
                .time("18:30")
                .stadium("잠실야구장")
                .homeTeam("LG 트윈스")
                .awayTeam("두산 베어스")
                .section("1루 테이블석 105블록")
                .row("3열")
                .seat("12번")
                .peopleCount(2)
                .price(55000)
                .reservationNumber("T-998877")
                .cheeringSide("HOME")
                .seatCategory("TABLE")
                .confidence(1.25)
                .build();

        TicketAutoFillEnricher.enrich(info);

        assertThat(info.getCheeringSide()).isEqualTo("HOME");
        assertThat(info.getSeatCategory()).isEqualTo("TABLE");
        assertThat(info.getConfidence()).isEqualTo(1.0);
        assertThat(info.getAutoFilledFields()).containsExactlyInAnyOrder(
                "gameDate",
                "gameTime",
                "stadium",
                "homeTeam",
                "awayTeam",
                "section",
                "cheeringSide",
                "seatCategory",
                "maxParticipants",
                "ticketPrice",
                "reservationNumber");
        assertThat(info.getMissingRequiredFields()).isEmpty();
    }

    @Test
    void enrichInfersCheeringSideAndSeatCategoryFromSectionFallback() {
        TicketInfo info = TicketInfo.builder()
                .date("2026-07-11")
                .stadium("잠실야구장")
                .homeTeam("LG")
                .awayTeam("두산")
                .section("홈응원 레드석 205블록")
                .price(22000)
                .build();

        TicketAutoFillEnricher.enrich(info);

        assertThat(info.getCheeringSide()).isEqualTo("HOME");
        assertThat(info.getSeatCategory()).isEqualTo("CHEERING");
        assertThat(info.getMissingRequiredFields()).isEmpty();
    }

    @Test
    void enrichReportsMissingRequiredFieldsWhenOcrIsPartial() {
        TicketInfo info = TicketInfo.builder()
                .date("2026-07-11")
                .stadium("사직야구장")
                .section("내야 지정석 102블록")
                .build();

        TicketAutoFillEnricher.enrich(info);

        assertThat(info.getSeatCategory()).isEqualTo("COMFORT");
        assertThat(info.getCheeringSide()).isNull();
        assertThat(info.getMissingRequiredFields())
                .containsExactly("matchup", "cheeringSide", "ticketPrice");
    }

    @ParameterizedTest
    @CsvSource({
            "홈 응원석, HOME",
            "원정 1루 응원석, AWAY",
            "어웨이석, AWAY",
            "중립석, NEUTRAL"
    })
    void enrichInfersCheeringSideFromExplicitWording(String section, String expected) {
        TicketInfo info = TicketInfo.builder().section(section).build();

        TicketAutoFillEnricher.enrich(info);

        assertThat(info.getCheeringSide()).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1루 내야석", "3루 응원석", "외야 그린석", "중앙 테이블석", "홈런존", "홈 플레이트 테이블석", "홈응원/원정응원"})
    void enrichLeavesCheeringSideEmptyWithoutExplicitWording(String section) {
        TicketInfo info = TicketInfo.builder().section(section).build();

        TicketAutoFillEnricher.enrich(info);

        assertThat(info.getCheeringSide()).isNull();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 5})
    void enrichDoesNotReportPartySizeOutsideSelectableRange(int peopleCount) {
        TicketInfo info = TicketInfo.builder().peopleCount(peopleCount).build();

        TicketAutoFillEnricher.enrich(info);

        assertThat(info.getAutoFilledFields()).doesNotContain("maxParticipants");
    }

    @Test
    void enrichHandlesNullSafely() {
        TicketAutoFillEnricher.enrich(null);
    }
}
