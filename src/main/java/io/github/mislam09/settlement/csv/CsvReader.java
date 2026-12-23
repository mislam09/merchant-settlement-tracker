package io.github.mislam09.settlement.csv;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * An RFC 4180 reader that keeps going after a damaged row. Each row carries the line on which it
 * starts, which differs from the row number once a quoted field contains a line break.
 */
public final class CsvReader implements Iterator<CsvReader.Row> {

    /** @param problem why the row could not be split into fields, or null */
    public record Row(int line, List<String> fields, String raw, String problem) {

        boolean isBlank() {
            return problem == null && fields.stream().allMatch(String::isBlank);
        }
    }

    public record Decoded(String text, String charset) {
    }

    private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");

    private final String text;
    private final char delimiter;
    private int position;
    private int line = 1;
    /** The number of fields in the first row, which is the header. */
    private int width;
    private Row next;

    public CsvReader(String text, char delimiter) {
        this.text = text;
        this.delimiter = delimiter;
        advance();
    }

    /**
     * Strict UTF-8 first, with or without a byte order mark, unless the mark says UTF-16. Older bank exports are
     * often Windows-1252, where every byte sequence is valid, so that is the fallback.
     */
    public static Decoded decode(byte[] content) {
        if (content.length >= 2 && (content[0] == (byte) 0xff && content[1] == (byte) 0xfe
                || content[0] == (byte) 0xfe && content[1] == (byte) 0xff)) {
            return new Decoded(new String(content, StandardCharsets.UTF_16), "UTF-16");
        }
        String text;
        String charset = "UTF-8";
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            text = new String(content, WINDOWS_1252);
            charset = "windows-1252";
        }
        return new Decoded(text.startsWith("\ufeff") ? text.substring(1) : text, charset);
    }

    @Override
    public boolean hasNext() {
        return next != null;
    }

    @Override
    public Row next() {
        if (next == null) {
            throw new NoSuchElementException();
        }
        Row row = next;
        advance();
        return row;
    }

    private void advance() {
        do {
            next = position < text.length() ? readRow() : null;
        } while (next != null && next.isBlank());
    }

    private Row readRow() {
        int startLine = line;
        int start = position;
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        boolean closed = false;
        boolean severalLines = false;
        String problem = null;
        while (position < text.length()) {
            char c = text.charAt(position++);
            if (quoted) {
                if (c == '"') {
                    if (position < text.length() && text.charAt(position) == '"') {
                        field.append('"');
                        position++;
                    } else {
                        quoted = false;
                        closed = true;
                    }
                } else {
                    if (endsLine(c)) {
                        line++;
                        severalLines = true;
                    }
                    field.append(c);
                }
            } else if (c == delimiter) {
                fields.add(field.toString());
                field.setLength(0);
                closed = false;
            } else if (c == '\n' || c == '\r') {
                if (!endsLine(c)) {
                    position++;
                }
                line++;
                break;
            } else if (c == '"' && field.isEmpty() && !closed) {
                quoted = true;
            } else if (closed && c != ' ') {
                problem = "Text follows a closing quote";
            } else if (!closed) {
                field.append(c);
            }
        }
        if (quoted) {
            return giveUpFirstLine(startLine, start, "A quoted field is never closed");
        }
        fields.add(field.toString());
        if (width == 0) {
            width = fields.size();
        } else if (severalLines && (problem != null || fields.size() != width || width > 1 && eachLineIsARow(start))) {
            return giveUpFirstLine(startLine, start, "A quote opens on this line, and the lines after it do not continue the row");
        }
        return new Row(startLine, fields, raw(start), problem);
    }

    /**
     * An open quote reaches for the next quote in the file, however far away, and everything between would be lost as
     * one long field. So only the line it is on is given up, and reading goes on after that.
     */
    private Row giveUpFirstLine(int startLine, int start, String problem) {
        position = endOfLine(start);
        line = startLine + 1;
        return new Row(startLine, List.of(), raw(start), problem);
    }

    /** Whether the row just read is more likely several rows, because each of its lines has all the fields. */
    private boolean eachLineIsARow(int start) {
        for (int from = start; from < position; from = endOfLine(from)) {
            if (text.substring(from, endOfLine(from)).chars().filter(c -> c == delimiter).count() != width - 1) {
                return false;
            }
        }
        return true;
    }

    /** The position after the line break that ends the line at {@code from}, or the end of the text. */
    private int endOfLine(int from) {
        int end = from;
        while (end < text.length() && text.charAt(end) != '\n' && text.charAt(end) != '\r') {
            end++;
        }
        return Math.min(end + (text.startsWith("\r\n", end) ? 2 : 1), text.length());
    }

    /** True for a line feed and for a carriage return without one. Called with the position after {@code c}. */
    private boolean endsLine(char c) {
        return c == '\n' || c == '\r' && !(position < text.length() && text.charAt(position) == '\n');
    }

    private String raw(int start) {
        return text.substring(start, position).stripTrailing();
    }
}
