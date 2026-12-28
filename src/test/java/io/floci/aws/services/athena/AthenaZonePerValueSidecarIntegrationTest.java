package io.floci.aws.services.athena;

import io.floci.aws.services.athena.model.QueryExecution;
import io.floci.aws.services.athena.model.QueryExecutionState;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static io.floci.aws.services.athena.AthenaResultSets.values;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Values that carry their zone one by one ({@link TrinoZonedTranslator}), end to end on the real sidecar. */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AthenaZonePerValueSidecarIntegrationTest {

    @Inject
    AthenaSidecarQueryRunner athena;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDocker();
    }

    @BeforeEach
    void createBucket() {
        athena.createBucket("athena-zone-per-value");
    }

    @AfterEach
    void deleteBucket() {
        athena.deleteBucket();
    }

    @Test
    void anIntervalColumnKeepsTheZone() {
        assertRows("SELECT x + iv, hour(x + iv) FROM (SELECT with_timezone(TIMESTAMP '2026-12-03 05:00:00', "
                + "'Asia/Tokyo') AS x, INTERVAL '1' DAY AS iv) AS s",
                "2026-12-04 05:00:00.000 Asia/Tokyo | 5");
    }

    @Test
    void anIntervalBeforeTheValueKeepsTheZone() {
        assertRows("SELECT INTERVAL '1' DAY + with_timezone(TIMESTAMP '2026-12-03 05:00:00', 'Asia/Tokyo')",
                "2026-12-04 05:00:00.000 Asia/Tokyo");
    }

    @Test
    void aMonthColumnIsAddedOnTheZonesCalendar() {
        assertRows("SELECT x + iv FROM (SELECT with_timezone(TIMESTAMP '2026-03-07 12:00:00', "
                + "'America/New_York') AS x, INTERVAL '1' MONTH AS iv) AS s",
                "2026-04-07 12:00:00.000 America/New_York");
    }

    @Test
    void aMixedCasePlusAnIntervalKeepsEachZone() {
        assertRows("SELECT COALESCE(CASE WHEN k = 1 THEN ts AT TIME ZONE 'Asia/Tokyo' ELSE ts AT TIME ZONE "
                + "'Europe/London' END + INTERVAL '1' DAY, ts AT TIME ZONE 'UTC') FROM (VALUES (1, "
                + "TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo'), (2, TIMESTAMP '2026-12-02 20:00:00', "
                + "'Europe/London')) AS t (k, ts, z) ORDER BY k",
                "2026-12-04 05:00:00.000 Asia/Tokyo",
                "2026-12-03 20:00:00.000 Europe/London");
    }

    @Test
    void aComputedZoneIsReadThroughACte() {
        assertRows("WITH m AS (SELECT k, ts, at_timezone(ts, z) AS x FROM (VALUES (1, TIMESTAMP '2026-12-02 "
                + "20:00:00', 'Asia/Tokyo'), (2, TIMESTAMP '2026-12-02 20:00:00', 'Europe/London')) AS t "
                + "(k, ts, z)) SELECT k, x, hour(x), x = ts, to_iso8601(x), CAST(x AS timestamp) FROM m "
                + "ORDER BY k",
                "1 | 2026-12-03 05:00:00.000 Asia/Tokyo | 5 | true | 2026-12-03T05:00:00.000+09:00 | 2026-12-02 20:00:00.000",
                "2 | 2026-12-02 20:00:00.000 Europe/London | 20 | true | 2026-12-02T20:00:00.000Z | 2026-12-02 20:00:00.000");
    }

    @Test
    void aComputedZoneIsComparedByInstantWithASubquery() {
        assertRows("WITH m AS (SELECT at_timezone(ts, z) AS x FROM (VALUES (1, TIMESTAMP '2026-12-02 "
                + "20:00:00', 'Asia/Tokyo'), (2, TIMESTAMP '2026-12-02 20:00:00', 'Europe/London')) AS t "
                + "(k, ts, z)) SELECT count(*) FROM m WHERE x IN (SELECT x AT TIME ZONE 'America/New_York' "
                + "FROM m)",
                "2");
    }

    @Test
    void aUnionAllKeepsEachBranchsZone() {
        assertRows("SELECT x, hour(x), date(x) FROM (SELECT TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE "
                + "'Asia/Tokyo' AS x UNION ALL SELECT TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE "
                + "'Europe/London') AS u ORDER BY 2",
                "2026-12-03 05:00:00.000 Asia/Tokyo | 5 | 2026-12-03",
                "2026-12-02 20:00:00.000 Europe/London | 20 | 2026-12-02");
    }

    @Test
    void aUnionAllShowsAValueWithoutAZoneInUtc() {
        assertRows("SELECT TIMESTAMP '2026-12-02 20:00:00' AT TIME ZONE 'Asia/Tokyo' UNION ALL SELECT "
                + "CAST(TIMESTAMP '2026-12-02 20:00:00' AS timestamp with time zone)",
                "2026-12-03 05:00:00.000 Asia/Tokyo",
                "2026-12-02 20:00:00.000 UTC");
    }

    @Test
    void anAggregateKeepsTheZoneOfItsValue() {
        assertRows("SELECT max(x), count(DISTINCT x) FROM (SELECT at_timezone(ts, z) AS x FROM (VALUES (1, "
                + "TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo'), (2, TIMESTAMP '2026-12-02 20:00:00', "
                + "'Europe/London')) AS t (k, ts, z) WHERE k = 1) AS s",
                "2026-12-03 05:00:00.000 Asia/Tokyo | 1");
    }

    @Test
    void aLagDefaultKeepsItsOwnZone() {
        assertRows("SELECT k, lag(at_timezone(ts, z), 1, ts AT TIME ZONE '+05:45') OVER (ORDER BY k) FROM "
                + "(VALUES (1, TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo'), (2, TIMESTAMP '2026-12-02 "
                + "20:00:00', 'Europe/London')) AS t (k, ts, z)",
                "1 | 2026-12-03 01:45:00.000 +05:45",
                "2 | 2026-12-03 05:00:00.000 Asia/Tokyo");
    }

    @Test
    void aStarKeepsTheZoneThroughSubqueries() {
        assertRows("SELECT * FROM (SELECT * FROM (SELECT k, at_timezone(ts, z) AS x FROM (VALUES (1, "
                + "TIMESTAMP '2026-12-02 20:00:00', 'Asia/Tokyo'), (2, TIMESTAMP '2026-12-02 20:00:00', "
                + "'Europe/London')) AS t (k, ts, z)) AS a) AS b WHERE k = 1",
                "1 | 2026-12-03 05:00:00.000 Asia/Tokyo");
    }

    @Test
    void aFunctionOfAColumnReadsItsZone() {
        assertRows("SELECT date_trunc('day', x), greatest(x, y), CAST(x AS varchar), x - y FROM (SELECT "
                + "at_timezone(ts, z) AS x, ts AT TIME ZONE 'UTC' AS y FROM (VALUES (1, TIMESTAMP "
                + "'2026-12-02 20:00:00', 'Asia/Tokyo'), (2, TIMESTAMP '2026-12-02 20:00:00', "
                + "'Europe/London')) AS t (k, ts, z) WHERE k = 1) AS s",
                "2026-12-03 00:00:00.000 Asia/Tokyo | 2026-12-03 05:00:00.000 Asia/Tokyo | 2026-12-03 05:00:00.000 Asia/Tokyo | 00:00:00");
    }

    @Test
    void aComputedIsoTimestampKeepsItsOffset() {
        assertRows("SELECT from_iso8601_timestamp(s) FROM (VALUES '2026-12-02T17:22:50+09:00', "
                + "'2026-12-02T17:22:50Z') AS t (s)",
                "2026-12-02 17:22:50.000 +09:00",
                "2026-12-02 17:22:50.000 UTC");
    }

    private void assertRows(String sql, String... expected) {
        QueryExecution execution = athena.execute(sql, null);
        assertEquals(QueryExecutionState.SUCCEEDED, execution.getStatus().getState(),
                execution.getStatus().getStateChangeReason());
        List<List<String>> rows = values(athena.results(execution));
        assertEquals(Arrays.asList(expected), rows.subList(1, rows.size()).stream()
                .map(row -> String.join(" | ", row)).toList());
    }
}
