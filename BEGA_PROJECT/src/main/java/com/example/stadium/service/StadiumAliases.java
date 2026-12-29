package com.example.stadium.service;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 경기·파티에 저장된 자유 표기 구장명을 stadiumId 로 해석한다.
 * 프론트엔드 {@code src/utils/stadiumDisplay.ts} 의 별칭 표와 같이 유지한다.
 */
final class StadiumAliases {

    private static final Map<String, List<String>> ALIASES = Map.of(
            "JAMSIL", List.of("잠실", "잠실야구장", "서울잠실야구장"),
            "GOCHEOK", List.of("고척", "고척스카이돔"),
            "INCHEON", List.of("인천", "문학", "인천SSG랜더스필드", "SSG랜더스필드", "문학야구장", "인천문학야구장"),
            "SUWON", List.of("수원", "수원KT위즈파크", "KT위즈파크"),
            "DAEJEON", List.of("대전", "대전한화생명볼파크", "한화생명볼파크", "대전한화생명이글스파크", "한화생명이글스파크"),
            "GWANGJU", List.of("광주", "광주KIA챔피언스필드", "광주기아챔피언스필드", "KIA챔피언스필드"),
            "DAEGU", List.of("대구", "대구삼성라이온즈파크", "삼성라이온즈파크", "라팍"),
            "CHANGWON", List.of("창원", "창원NC파크", "NC파크"),
            "SAJIK", List.of("부산", "사직", "사직야구장", "부산사직야구장"));

    private static final Map<String, String> ID_BY_KEY = buildIndex();

    private StadiumAliases() {
    }

    static Optional<String> resolve(String name) {
        return name == null ? Optional.empty() : Optional.ofNullable(ID_BY_KEY.get(key(name)));
    }

    private static Map<String, String> buildIndex() {
        Map<String, String> index = new HashMap<>();
        ALIASES.forEach((stadiumId, names) -> {
            index.put(key(stadiumId), stadiumId);
            names.forEach(name -> index.put(key(name), stadiumId));
        });
        return Map.copyOf(index);
    }

    private static String key(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("[\\s\\-_/()·.]", "");
    }
}
