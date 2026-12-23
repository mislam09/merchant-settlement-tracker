package io.github.mislam09.settlement.csv;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.mislam09.settlement.csv.CsvReader.Row;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CsvReaderTest {

    private static List<Row> read(String text) {
        List<Row> rows = new ArrayList<>();
        new CsvReader(text, ',').forEachRemaining(rows::add);
        return rows;
    }

    @Test
    void keepsQuotedDelimitersQuotesAndLineBreaks() {
        List<Row> rows = read("a,\"b,\"\"c\"\"\nd\",e\r\nf,,\n");
        assertThat(rows).extracting(Row::fields).containsExactly(List.of("a", "b,\"c\"\nd", "e"), List.of("f", "", ""));
    }

    @Test
    void countsLinesAndNotRows() {
        List<Row> rows = read("h1,h2\n\"two\nlines\",x\n\n,\nlast,y");
        assertThat(rows).extracting(Row::line).containsExactly(1, 2, 6);
    }

    @Test
    void readsOldMacLineEndings() {
        assertThat(read("a,b\rc,d\r")).extracting(Row::line).containsExactly(1, 2);
    }

    @Test
    void losesOnlyTheLineOnWhichAQuoteIsNeverClosed() {
        List<Row> rows = read("a,b\nc,\"open\ne,f\ng,h\n");
        assertThat(rows).extracting(Row::line).containsExactly(1, 2, 3, 4);
        assertThat(rows.get(1).problem()).isEqualTo("A quoted field is never closed");
        assertThat(rows.get(1).raw()).isEqualTo("c,\"open");
        assertThat(rows.get(2).fields()).containsExactly("e", "f");
    }

    /** The next quote in the file belongs to another row, and everything up to it would count as one field. */
    @Test
    void anOpenQuoteDoesNotSwallowRowsUpToTheNextQuotedField() {
        List<Row> rows = read("id,text\n1,\"open\n2,b\n3,c\n4,\"quoted\"\n5,e\n");
        assertThat(rows).extracting(Row::line).containsExactly(1, 2, 3, 4, 5, 6);
        assertThat(rows).extracting(row -> row.problem() == null).containsExactly(true, false, true, true, true, true);
        assertThat(rows.get(4).fields()).containsExactly("4", "quoted");
    }

    @Test
    void anOpenQuoteThatHappensToCloseAtTheRightWidthStillSwallowsNothing() {
        List<Row> rows = read("id,text,note\n1,\"open,x\n2,b,y\n3,12\",z\n4,d,w\n");
        assertThat(rows).extracting(Row::line).containsExactly(1, 2, 3, 4, 5);
        assertThat(rows.get(1).problem()).isNotNull();
        assertThat(rows.get(2).fields()).containsExactly("2", "b", "y");
        assertThat(rows.get(3).fields()).containsExactly("3", "12\"", "z");
    }

    @Test
    void losesOneLineOnlyWhateverTheLineEndings() {
        assertThat(read("a,b\rc,\"open\re,f\r")).extracting(Row::line).containsExactly(1, 2, 3);
        assertThat(read("a,b\r\nc,\"open\r\ne,f\r\n")).extracting(Row::line).containsExactly(1, 2, 3);
    }

    @Test
    void keepsAnAddressOverSeveralLines() {
        List<Row> rows = read("id,address,city\n1,\"12 Main St\nSuite 4, rear\nTX\",Denton\n2,b,c\n");
        assertThat(rows).extracting(Row::line).containsExactly(1, 2, 5);
        assertThat(rows.get(1).fields()).containsExactly("1", "12 Main St\nSuite 4, rear\nTX", "Denton");
    }

    @Test
    void reportsTextAfterAClosingQuote() {
        List<Row> rows = read("a,\"b\"c\nd,e\n");
        assertThat(rows.get(0).problem()).isEqualTo("Text follows a closing quote");
        assertThat(rows.get(1).problem()).isNull();
    }

    @Test
    void keepsAQuoteInTheMiddleOfAnUnquotedField() {
        assertThat(read("5\" plate,x")).extracting(Row::fields).containsExactly(List.of("5\" plate", "x"));
    }

    @Test
    void removesTheByteOrderMark() {
        CsvReader.Decoded decoded = CsvReader.decode("\ufefforder_id\n".getBytes(StandardCharsets.UTF_8));
        assertThat(decoded.text()).isEqualTo("order_id\n");
        assertThat(decoded.charset()).isEqualTo("UTF-8");
    }

    @Test
    void readsTheUtf16ThatSpreadsheetsWrite() {
        CsvReader.Decoded decoded = CsvReader.decode("\ufeffCaf\u00e9,5\n".getBytes(StandardCharsets.UTF_16LE));
        assertThat(decoded.text()).isEqualTo("Caf\u00e9,5\n");
        assertThat(decoded.charset()).isEqualTo("UTF-16");
    }

    @Test
    void fallsBackToWindows1252() {
        CsvReader.Decoded decoded = CsvReader.decode("Caf\u00e9 \u20ac5".getBytes(Charset.forName("windows-1252")));
        assertThat(decoded.text()).isEqualTo("Caf\u00e9 \u20ac5");
        assertThat(decoded.charset()).isEqualTo("windows-1252");
    }
}
