package io.github.mislam09.settlement.db;

import java.io.IOException;
import java.io.StringReader;
import java.sql.SQLException;
import java.util.List;
import java.util.stream.Stream;
import org.postgresql.PGConnection;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Sends many rows to PostgreSQL with COPY, on the connection of the current transaction. */
@Component
public class BulkCopy {

    private final JdbcTemplate jdbc;

    BulkCopy(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @param columns comma-separated column names, in the order of the values */
    public void copy(String table, String columns, Stream<List<?>> rows) {
        StringBuilder csv = new StringBuilder();
        rows.forEach(row -> {
            for (int i = 0; i < row.size(); i++) {
                if (i > 0) {
                    csv.append(',');
                }
                if (row.get(i) != null) {
                    csv.append('"').append(row.get(i).toString().replace("\"", "\"\"")).append('"');
                }
            }
            csv.append('\n');
        });
        jdbc.execute((ConnectionCallback<Long>) connection -> {
            try {
                return connection.unwrap(PGConnection.class).getCopyAPI().copyIn(
                        "copy " + table + " (" + columns + ") from stdin (format csv)", new StringReader(csv.toString()));
            } catch (IOException e) {
                throw new SQLException("Could not send rows to the database", e);
            }
        });
    }
}
