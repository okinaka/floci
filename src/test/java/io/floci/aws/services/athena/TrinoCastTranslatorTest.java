package io.floci.aws.services.athena;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TrinoCastTranslatorTest {

    @Test
    void writesNestedTypesInDuckDbSyntax() {
        assertCast("ARRAY<JSON>", "JSON[]");
        assertCast("array(array(varchar(10)))", "varchar(10)[][]");
        assertCast("integer array", "integer[]");
        assertCast("MAP<varchar, ARRAY(bigint)>", "MAP(varchar, bigint[])");
        assertCast("ROW(a bigint, \"b c\" ARRAY(varchar), timestamp(3) with time zone, double precision)",
                "STRUCT(a bigint, \"b c\" varchar[], field2 timestamp with time zone, field3 double precision)");
        assertCast("decimal(10, 2)", "decimal(10, 2)");
        assertCast("timestamp(6)", "timestamp(6)");
        assertCast("timestamp(6) with time zone", "timestamp with time zone");
    }

    @Test
    void writesACastInsideAnyOtherExpression() {
        assertEquals("WITH c AS (SELECT CASE WHEN TRY_CAST(CAST(x AS JSON[]) AS JSON) IS NULL THEN 1 END FROM t)\n"
                        + "SELECT * FROM c JOIN u ON c.a = CAST(u.a AS MAP(varchar, bigint))",
                translate("WITH c AS (SELECT CASE WHEN TRY_CAST(CAST(x AS ARRAY(JSON)) AS JSON) IS NULL THEN 1 END FROM t)\n"
                        + "SELECT * FROM c JOIN u ON c.a = CAST(u.a AS MAP(varchar, bigint))"));
    }

    @Test
    void leavesEverythingElseAsWritten() {
        String sql = "  SELECT 'CAST(x AS ARRAY<JSON>)', \"CAST(x AS ARRAY<JSON>)\", /* CAST(x AS ARRAY<JSON>) */ a  -- end";
        assertEquals(sql, translate(sql));
    }

    @Test
    void countsCharactersPastTheBasicPlane() {
        assertEquals("SELECT '\uD83D\uDE00', CAST(x AS JSON[]), '\uD83D\uDE00' FROM t",
                translate("SELECT '\uD83D\uDE00', CAST(x AS ARRAY<JSON>), '\uD83D\uDE00' FROM t"));
    }

    @Test
    void doesNotReadWhatTrinoRefuses() {
        assertEquals(Optional.empty(), TrinoCastTranslator.translate("SELECT CAST(x AS ARRAY<JSON>"));
        assertEquals(Optional.empty(), TrinoCastTranslator.translate("SELECT x::VARCHAR"));
    }

    private static void assertCast(String trino, String duckDb) {
        assertEquals("SELECT CAST(x AS " + duckDb + ") FROM t", translate("SELECT CAST(x AS " + trino + ") FROM t"));
    }

    private static String translate(String sql) {
        return TrinoCastTranslator.translate(sql).orElseThrow();
    }
}
