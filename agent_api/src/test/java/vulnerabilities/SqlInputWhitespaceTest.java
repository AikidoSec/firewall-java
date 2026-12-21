package vulnerabilities;

import static dev.aikido.agent_api.vulnerabilities.sql_injection.SqlDetector.detectSqlInjection;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;

import dev.aikido.agent_api.vulnerabilities.sql_injection.Dialect;
import dev.aikido.agent_api.vulnerabilities.sql_injection.WasmSQLInterface;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SqlInputWhitespaceTest {
    private final Dialect dialect = new Dialect("postgresql");

    @ParameterizedTest
    @ValueSource(strings = {"\t", "\n", "\u000B", "\f", "\r", "  ", "\t \n"})
    void normalizedInputReachesDetectorWithoutRewritingQuery(String separator) {
        String sql = "-- label lookup\nselect 'north wing', 'level  2'";

        try (var detector = mockStatic(WasmSQLInterface.class)) {
            detector.when(() -> WasmSQLInterface.detectSqlInjection(sql, "north wing", dialect))
                    .thenReturn(true);

            assertTrue(detectSqlInjection(sql, "north" + separator + "wing", dialect));
            detector.verify(() -> WasmSQLInterface.detectSqlInjection(sql, "north wing", dialect));
            detector.verifyNoMoreInteractions();
        }
    }

    @Test
    void normalizedInputCanMatchWhenOriginalInputIsLongerThanQuery() {
        String sql = "select 'north wing'";
        String input = "north" + " ".repeat(sql.length()) + "wing";

        try (var detector = mockStatic(WasmSQLInterface.class)) {
            detectSqlInjection(sql, input, dialect);

            detector.verify(() -> WasmSQLInterface.detectSqlInjection(sql, "north wing", dialect));
            detector.verifyNoMoreInteractions();
        }
    }

    @Test
    void normalizedInputInSqlLiteralIsBenign() {
        assertTrue(WasmSQLInterface.initialize(), "SQL detection requires the WASM engine");
        assertFalse(detectSqlInjection("select 'north wing'", "north  wing", dialect));
    }
}
