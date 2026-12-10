package com.example.kbo.util;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * KBO 경기일 기준 "오늘"을 DB 세션 타임존이 아닌 KST(Asia/Seoul)로 고정해서 계산한다.
 *
 * <p>native query 의 {@code CURRENT_DATE} 는 DB 세션 타임존(대부분 UTC)을 따르므로 KST 00:00~09:00 에는
 * 하루 전 날짜가 된다. 쿼리에는 이 값을 바인딩 파라미터로 전달한다.
 */
public final class KstDates {

    public static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private KstDates() {
    }

    /** 주어진 Clock 의 현재 시각을 KST 로 환산한 날짜. */
    public static LocalDate today(Clock clock) {
        return LocalDate.now(clock.withZone(KST));
    }
}
