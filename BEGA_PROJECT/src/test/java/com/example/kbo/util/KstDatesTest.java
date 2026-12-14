package com.example.kbo.util;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class KstDatesTest {

    @Test
    void todayUsesKstDateEvenWhenClockZoneIsUtc() {
        // 2026-05-20T00:30+09:00 == 2026-05-19T15:30Z
        Clock utcClock = Clock.fixed(Instant.parse("2026-05-19T15:30:00Z"), ZoneOffset.UTC);

        assertThat(LocalDate.now(utcClock)).isEqualTo(LocalDate.of(2026, 5, 19));
        assertThat(KstDates.today(utcClock)).isEqualTo(LocalDate.of(2026, 5, 20));
    }

    @Test
    void todayIsIndependentOfClockZone() {
        Instant instant = Instant.parse("2026-05-19T14:59:59Z"); // KST 23:59:59 on 05-19
        for (String zone : new String[] {"UTC", "America/Los_Angeles", "Asia/Seoul", "Pacific/Kiritimati"}) {
            Clock clock = Clock.fixed(instant, ZoneId.of(zone));
            assertThat(KstDates.today(clock)).isEqualTo(LocalDate.of(2026, 5, 19));
        }
        assertThat(KstDates.today(Clock.fixed(Instant.parse("2026-05-19T15:00:00Z"), ZoneOffset.UTC)))
                .isEqualTo(LocalDate.of(2026, 5, 20));
    }

    @Test
    void kstConstantIsAsiaSeoul() {
        assertThat(KstDates.KST).isEqualTo(ZoneId.of("Asia/Seoul"));
    }
}
