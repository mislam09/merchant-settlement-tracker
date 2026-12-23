package io.github.mislam09.settlement.imports;

import io.github.mislam09.settlement.money.AmountParser.DecimalStyle;
import io.github.mislam09.settlement.money.Money;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Component
public class FileFormatStore {

    private static final int LONGEST_NAME = 80;

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    FileFormatStore(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public List<FileFormat> all() {
        return jdbc.sql("select * from file_formats order by kind, name").query(this::read).list();
    }

    public FileFormat get(long id) {
        return jdbc.sql("select * from file_formats where id = ?").param(id).query(this::read).optional()
                .orElseThrow(() -> new IllegalArgumentException("There is no file format " + id));
    }

    /** @throws IllegalArgumentException with a message for the user if the format could not work */
    public void add(FileFormat format) {
        if (format.name().isBlank()) {
            throw new IllegalArgumentException("Give the format a name.");
        }
        if (format.name().length() > LONGEST_NAME) {
            throw new IllegalArgumentException("The name is longer than " + LONGEST_NAME + " characters.");
        }
        if (format.defaultCurrency() != null) {
            Money.exponent(format.defaultCurrency());
        }
        try {
            format.dateFormatter();
        } catch (IllegalArgumentException | DateTimeException e) {
            throw new IllegalArgumentException("The date pattern \"" + format.datePattern() + "\" is not valid: " + e.getMessage(), e);
        }
        try {
            jdbc.sql("""
                            insert into file_formats (kind, name, delimiter, decimal_style, date_pattern, zone, default_currency, columns)
                            values (?, ?, ?, ?, ?, ?, ?, ?::jsonb)""")
                    .params(format.kind().name(), format.name().strip(), String.valueOf(format.delimiter()),
                            format.decimalStyle().name(), format.datePattern(),
                            format.zone() == null ? null : format.zone().getId(), format.defaultCurrency(),
                            json.writeValueAsString(format.columns())).update();
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("There is already a format called \"" + format.name().strip() + "\".", e);
        }
    }

    private FileFormat read(ResultSet rs, int row) throws SQLException {
        Map<Field, String> columns = new EnumMap<>(Field.class);
        columns.putAll(json.readValue(rs.getString("columns"), new TypeReference<Map<Field, String>>() {
        }));
        return new FileFormat(rs.getLong("id"), ImportKind.valueOf(rs.getString("kind")), rs.getString("name"),
                rs.getString("delimiter").charAt(0), DecimalStyle.valueOf(rs.getString("decimal_style")),
                rs.getString("date_pattern"), rs.getString("zone") == null ? null : ZoneId.of(rs.getString("zone")),
                rs.getString("default_currency"), columns);
    }
}
