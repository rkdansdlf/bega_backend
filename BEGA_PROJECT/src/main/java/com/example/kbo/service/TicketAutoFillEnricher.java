package com.example.kbo.service;

import com.example.kbo.dto.TicketInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.util.StringUtils;

/**
 * 티켓 OCR 결과에서 파티 생성 자동 입력에 필요한 파생 필드(응원 방향, 좌석 카테고리)를 보강하고
 * 자동 입력된 항목과 수동 확인이 필요한 누락 항목 목록을 계산한다.
 */
public final class TicketAutoFillEnricher {

    private static final Set<String> VALID_CHEERING_SIDES = Set.of("HOME", "AWAY", "NEUTRAL");
    private static final Set<String> VALID_SEAT_CATEGORIES = Set.of(
            "CHEERING",
            "TABLE",
            "PREMIUM",
            "EXCITING",
            "COMFORT",
            "SPECIAL",
            "OUTFIELD");

    private static final Pattern HOME_WORDING = Pattern.compile("홈\\s*(응원|팀)|^홈석?$");

    private TicketAutoFillEnricher() {
    }

    public static void enrich(TicketInfo info) {
        if (info == null) {
            return;
        }

        String normalizedSide = normalizeCheeringSide(info.getCheeringSide());
        if (normalizedSide == null) {
            normalizedSide = inferExplicitCheeringSide(info.getSection());
        }
        info.setCheeringSide(normalizedSide);

        String normalizedCategory = normalizeSeatCategory(info.getSeatCategory());
        if (normalizedCategory == null) {
            normalizedCategory = inferSeatCategoryFromSection(info.getSection());
        }
        info.setSeatCategory(normalizedCategory);

        if (info.getConfidence() != null) {
            double clamped = Math.max(0.0, Math.min(1.0, info.getConfidence()));
            info.setConfidence(clamped);
        }

        List<String> autoFilled = new ArrayList<>();
        if (StringUtils.hasText(info.getDate())) {
            autoFilled.add("gameDate");
        }
        if (StringUtils.hasText(info.getTime())) {
            autoFilled.add("gameTime");
        }
        if (StringUtils.hasText(info.getStadium())) {
            autoFilled.add("stadium");
        }
        if (StringUtils.hasText(info.getHomeTeam())) {
            autoFilled.add("homeTeam");
        }
        if (StringUtils.hasText(info.getAwayTeam())) {
            autoFilled.add("awayTeam");
        }
        boolean hasSeatInfo = StringUtils.hasText(info.getSection())
                || StringUtils.hasText(info.getRow())
                || StringUtils.hasText(info.getSeat());
        if (hasSeatInfo) {
            autoFilled.add("section");
        }
        if (StringUtils.hasText(info.getCheeringSide())) {
            autoFilled.add("cheeringSide");
        }
        if (StringUtils.hasText(info.getSeatCategory())) {
            autoFilled.add("seatCategory");
        }
        if (info.getPeopleCount() != null && info.getPeopleCount() >= 2 && info.getPeopleCount() <= 4) {
            autoFilled.add("maxParticipants");
        }
        if (info.getPrice() != null && info.getPrice() > 0) {
            autoFilled.add("ticketPrice");
        }
        if (StringUtils.hasText(info.getReservationNumber())) {
            autoFilled.add("reservationNumber");
        }
        info.setAutoFilledFields(List.copyOf(autoFilled));

        List<String> missing = new ArrayList<>();
        if (!StringUtils.hasText(info.getDate())) {
            missing.add("gameDate");
        }
        if (!StringUtils.hasText(info.getStadium())) {
            missing.add("stadium");
        }
        if (!StringUtils.hasText(info.getHomeTeam()) || !StringUtils.hasText(info.getAwayTeam())) {
            missing.add("matchup");
        }
        if (!hasSeatInfo) {
            missing.add("section");
        }
        if (!StringUtils.hasText(info.getCheeringSide())) {
            missing.add("cheeringSide");
        }
        if (info.getPrice() == null || info.getPrice() <= 0) {
            missing.add("ticketPrice");
        }
        info.setMissingRequiredFields(List.copyOf(missing));
    }

    private static String normalizeCheeringSide(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String trimmed = raw.trim();
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (VALID_CHEERING_SIDES.contains(upper)) {
            return upper;
        }
        return inferExplicitCheeringSide(trimmed);
    }

    /**
     * 응원 방향이 명시된 표현만 인정한다. 홈 팀이 쓰는 방향(1루/3루)은 구장마다 다르고
     * 외야·중앙은 중립을 뜻하지 않으며, 서로 다른 방향이 함께 있으면 판정하지 않는다.
     */
    private static String inferExplicitCheeringSide(String text) {
        if (!StringUtils.hasText(text)) {
            return null;
        }
        String trimmed = text.trim();
        List<String> matched = new ArrayList<>();
        if (HOME_WORDING.matcher(trimmed).find()) {
            matched.add("HOME");
        }
        if (trimmed.contains("원정") || trimmed.contains("어웨이")) {
            matched.add("AWAY");
        }
        if (trimmed.contains("중립")) {
            matched.add("NEUTRAL");
        }
        return matched.size() == 1 ? matched.get(0) : null;
    }

    private static String normalizeSeatCategory(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String trimmed = raw.trim();
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (VALID_SEAT_CATEGORIES.contains(upper)) {
            return upper;
        }
        return inferSeatCategoryFromSection(trimmed);
    }

    private static String inferSeatCategoryFromSection(String section) {
        if (!StringUtils.hasText(section)) {
            return null;
        }
        String text = section.trim();
        String upper = text.toUpperCase(Locale.ROOT);
        if (text.contains("테이블")) {
            return "TABLE";
        }
        if (text.contains("응원") || text.contains("레드") || text.contains("오렌지")) {
            return "CHEERING";
        }
        if (text.contains("익사이팅")) {
            return "EXCITING";
        }
        if (text.contains("프리미엄") || text.contains("스카이박스") || upper.contains("VIP")) {
            return "PREMIUM";
        }
        if (text.contains("외야") || text.contains("그린")) {
            return "OUTFIELD";
        }
        if (text.contains("특화") || text.contains("패밀리") || text.contains("휠체어")) {
            return "SPECIAL";
        }
        if (text.contains("네이비") || text.contains("블루") || text.contains("내야") || text.contains("일반")) {
            return "COMFORT";
        }
        return null;
    }
}
