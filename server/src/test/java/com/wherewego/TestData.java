package com.wherewego;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 실제 데이터가 있어야 의미가 있는 테스트의 전제.
 *
 * <p>CI 는 빈 PostGIS 에 마이그레이션만 올린 DB 로 돈다. 그래프(역·노선)와 POI 는 로컬에서 빌드·적재해
 * 덤프로 옮기는 데이터라 거기엔 없다. 그런 환경에서는 실패가 아니라 <b>건너뛰기</b>로 드러내고,
 * 데이터가 든 로컬 DB 에서는 그대로 돈다.
 */
public final class TestData {

    private TestData() {}

    /** 활성 그래프 빌드가 없으면 건너뛴다. 역 이름 찾기·좌표 스냅·행렬 계산이 전부 그래프에 기댄다. */
    public static void assumeActiveGraph(JdbcTemplate jdbc) {
        Boolean active = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM graph_build WHERE is_active)", Boolean.class);
        assumeTrue(Boolean.TRUE.equals(active), "활성 그래프 빌드가 없다 — 데이터가 든 DB 에서만 돈다");
    }

    /** 영업 중인 POI 가 하나도 없으면 건너뛴다. */
    public static void assumeActivePoi(JdbcTemplate jdbc) {
        Boolean any = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM poi WHERE status = 'ACTIVE')", Boolean.class);
        assumeTrue(Boolean.TRUE.equals(any), "POI 가 없다 — 적재된 DB 에서만 돈다");
    }
}
