package com.example.kbo.repository;

/**
 * GameRepository native query 에서 공유하는 SQL 조각.
 *
 * <p>annotation 값으로 쓰이므로 반드시 컴파일 타임 상수(리터럴 연결)여야 한다.
 */
final class GameStatusSql {

    /**
     * "완료된 결과" 필터. 쿼리의 {@code game g} alias 를 전제로 하며 {@code :todayKst}
     * (KST 기준 오늘, {@code LocalDate}) 바인딩 파라미터가 필요하다.
     *
     * <p>종료 계열 원본 상태이거나, 원본 상태가 비어 있거나 SCHEDULED 인데 경기일이 KST 오늘보다 이전이면
     * (오늘 제외) 결과가 확정된 경기로 본다. 상태 목록은 GameStatusResolver 의 종료 상태에 DRAW/TIE/D 를 더한 기존 목록 그대로다.
     */
    static final String COMPLETED_RESULT_FILTER = ""
            + "AND (\n"
            + "    UPPER(TRIM(COALESCE(g.game_status, ''))) IN (\n"
            + "        'COMPLETED', 'DRAW', 'FINAL', 'FINISHED', 'DONE', 'END', 'E', 'F', 'TIE', 'D'\n"
            + "    )\n"
            + "    OR (\n"
            + "        UPPER(TRIM(COALESCE(g.game_status, ''))) IN ('', 'SCHEDULED')\n"
            + "        AND g.game_date < :todayKst\n"
            + "    )\n"
            + ")\n";

    private GameStatusSql() {
    }
}
