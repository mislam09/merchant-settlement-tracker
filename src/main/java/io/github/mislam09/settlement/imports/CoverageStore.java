package io.github.mislam09.settlement.imports;

import io.github.mislam09.settlement.matching.Coverage;
import io.github.mislam09.settlement.matching.Coverage.Source;
import io.github.mislam09.settlement.matching.DateRange;
import java.time.LocalDate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class CoverageStore {

    private final JdbcClient jdbc;

    CoverageStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Coverage read() {
        return new Coverage(jdbc.sql("select i.kind, i.without_payout_ids, c.* from import_coverage c join imports i on i.id = c.import_id")
                .query((rs, i) -> {
                    ImportKind kind = ImportKind.valueOf(rs.getString("kind"));
                    return new Source(RecordTable.of(kind).recordKind(), rs.getString("currency"),
                            new DateRange(rs.getObject("first_on", LocalDate.class), rs.getObject("last_on", LocalDate.class)),
                            kind == ImportKind.PROCESSOR && !rs.getBoolean("without_payout_ids"));
                }).list());
    }
}
