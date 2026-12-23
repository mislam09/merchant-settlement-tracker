package io.github.mislam09.settlement.imports;

import io.github.mislam09.settlement.settings.Settings;
import io.github.mislam09.settlement.settings.SettingsStore;
import java.time.ZoneId;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Uploaded files, kept as they came. */
@Component
class StoredFiles {

    private record StoredFile(ImportKind kind, Long formatId, byte[] content, String currency, String zone) {
    }

    private final JdbcClient jdbc;
    private final FileFormatStore formats;
    private final SettingsStore settings;

    StoredFiles(JdbcClient jdbc, FileFormatStore formats, SettingsStore settings) {
        this.jdbc = jdbc;
        this.formats = formats;
        this.settings = settings;
    }

    /** Reads the file with the present settings and remembers them. */
    ParsedFile parse(long importId) {
        Settings now = settings.get();
        jdbc.sql("update imports set read_currency = ?, read_zone = ? where id = ?")
                .params(now.defaultCurrency(), now.businessZone().getId(), importId).update();
        return parseAgain(importId);
    }

    /** Reads the file as it was read before, although dates follow the present time zone of the business. */
    ParsedFile parseAgain(long importId) {
        StoredFile file = jdbc.sql("select kind, format_id, content, read_currency, read_zone from imports where id = ?").param(importId)
                .query((rs, i) -> new StoredFile(ImportKind.valueOf(rs.getString("kind")), rs.getObject("format_id", Long.class),
                        rs.getBytes("content"), rs.getString("read_currency"), rs.getString("read_zone"))).single();
        FileFormat format = file.formatId() == null ? FileFormat.standard(file.kind()) : formats.get(file.formatId());
        return FileParser.parse(file.content(), format.orElse(file.currency(), ZoneId.of(file.zone())), settings.get().businessZone());
    }
}
