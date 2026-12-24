package io.github.mislam09.settlement.imports;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.github.mislam09.settlement.IntegrationTest;
import io.github.mislam09.settlement.imports.ImportQueries.ImportView;
import io.github.mislam09.settlement.imports.ImportQueries.NoteView;
import io.github.mislam09.settlement.money.AmountParser.DecimalStyle;
import io.github.mislam09.settlement.review.ReviewQueries;
import io.github.mislam09.settlement.review.ReviewService;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ImportTest extends IntegrationTest {

    private static final String SALES = "order_id,sold_at,amount,currency,tender\n";
    private static final String PROCESSOR = "entry_id,type,created_at,order_id,gross,fee,net,currency,payout_id\n";
    private static final String BANK = "booked_on,description,reference,amount,currency\n";

    @Autowired
    private FileFormatStore formats;
    @Autowired
    private ReviewService review;
    @Autowired
    private ReviewQueries reviewQueries;

    @Test
    void theSameFileTwiceIsImportedOnce() {
        String file = SALES + "1001,2026-12-01 10:00,45.00,USD,card\n";
        ImportView first = importFile("sales.csv", file);
        ImportService.Receipt second = imports.accept("renamed.csv", file.getBytes(StandardCharsets.UTF_8), null, "pat");
        assertThat(second).isEqualTo(new ImportService.Receipt(first.id(), true));
        assertThat(count("imports")).isEqualTo(1);
        assertThat(count("jobs")).as("one import and one reconciliation").isEqualTo(2);
    }

    @Test
    void anOverlappingExportAddsOnlyWhatIsNew() {
        importFile("a.csv", SALES + "1001,2026-12-01 10:00,45.00,USD,card\n1002,2026-12-01 11:00,12.00,USD,card\n");
        ImportView second = importFile("b.csv", SALES + "1002,2026-12-01T11:00:00,\"12.00\",USD,card\n1003,2026-12-02 09:00,8.00,USD,card\n");
        assertThat(second).extracting(ImportView::added, ImportView::known, ImportView::conflicting).containsExactly(1, 1, 0);
        assertThat(count("sales")).isEqualTo(3);
    }

    @Test
    void keepsTwoIdenticalBankLinesAndRecognisesBothAgain() {
        String parking = "2026-12-07,PARKING,,-25.00,USD\n";
        ImportView first = importFile("a.csv", BANK + parking + parking + "2026-12-08,RENT,,-900.00,USD\n");
        assertThat(first.added()).isEqualTo(3);
        ImportView overlapping = importFile("b.csv", BANK + "2026-12-06,FEE,,-1.00,USD\n" + parking + parking);
        assertThat(overlapping).extracting(ImportView::added, ImportView::known).containsExactly(1, 2);
        ImportView third = importFile("c.csv", BANK + parking + parking + parking);
        assertThat(third).as("a third identical payment is new").extracting(ImportView::added, ImportView::known).containsExactly(1, 2);
    }

    @Test
    void aRowRepeatedWithinAFileCountsOnce() {
        ImportView view = importFile("a.csv", SALES + "1001,2026-12-01 10:00,45.00,USD,card\n1001,2026-12-01 10:00,45.00,USD,card\n");
        assertThat(view).extracting(ImportView::added, ImportView::known).containsExactly(1, 1);
        assertThat(importQueries.notes(view.id())).extracting(NoteView::line, NoteView::outcome).containsExactly(tuple(3, "REPEATED"));
    }

    @Test
    void flagsAKnownIdWithOtherContentsAndKeepsTheRecordedVersion() {
        importFile("a.csv", SALES + "1001,2026-12-01 10:00,45.00,USD,card\n");
        ImportView resent = importFile("b.csv", SALES + "1001,2026-12-01 10:00,54.00,USD,card\n");
        assertThat(resent).extracting(ImportView::added, ImportView::known, ImportView::conflicting).containsExactly(0, 0, 1);
        assertThat(recordedAmount()).isEqualTo(4500);
        assertThat(importQueries.notes(resent.id())).singleElement().satisfies(note -> {
            assertThat(note.line()).isEqualTo(2);
            assertThat(note.message()).contains("1001", "different amount");
        });
        assertThat(reviewQueries.detail(openDiscrepancy("CONFLICTING_RECORD")).orElseThrow().actual().shown()).singleElement()
                .satisfies(view -> assertThat(view.amount().minor()).isEqualTo(5400));
        assertThat(jdbc.queryForObject("select reason from discrepancies where type = 'CONFLICTING_RECORD'", String.class))
                .contains("Line 2 of b.csv", "amount was 45.00 USD and is now 54.00 USD");

        importFile("c.csv", SALES + "1001,2026-12-01 10:00,54.00,USD,card\n1002,2026-12-01 10:00,1.00,USD,card\n");
        assertThat(count("record_conflicts")).as("the same difference is raised once").isEqualTo(1);
    }

    @Test
    void keepsAConflictHoweverLongItsTextIs() {
        String text = new Random(1).ints(1_300, 0x4e00, 0x9fff).collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        String row = "2026-12-01," + text.substring(0, 450) + "," + text.substring(450, 900) + "," + text.substring(900, 1_300);
        importFile("a.csv", "booked_on,description,reference,line_id,amount,currency\n" + row + ",5.00,USD\n");
        ImportView resent = importFile("b.csv", "booked_on,description,reference,line_id,amount,currency\n" + row + ",6.00,USD\n");
        assertThat(resent.conflicting()).isEqualTo(1);
        assertThat(openTypes()).contains("CONFLICTING_RECORD");
    }

    @Test
    void aConflictCanBeSettledEitherWay() {
        importFile("a.csv", SALES + "1001,2026-12-01 10:00,45.00,USD,card\n");
        importFile("b.csv", SALES + "1001,2026-12-01 10:00,54.00,USD,card\n");
        long first = openDiscrepancy("CONFLICTING_RECORD");
        review.accept(first, reviewQueries.detail(first).orElseThrow().item().fingerprint(), "The till was right", "pat");
        jobs.requestReconciliation();
        runJobs();
        assertThat(recordedAmount()).isEqualTo(4500);
        assertThat(openTypes()).doesNotContain("CONFLICTING_RECORD");

        importFile("c.csv", SALES + "1001,2026-12-01 10:00,55.00,USD,card\n");
        review.useNewVersion(openDiscrepancy("CONFLICTING_RECORD"), "Corrected by the shop", "pat");
        runJobs();
        assertThat(recordedAmount()).isEqualTo(5500);
        assertThat(openTypes()).as("the settled conflict over 54.00 stays settled").doesNotContain("CONFLICTING_RECORD");

        importFile("d.csv", SALES + "1001,2026-12-01 10:00,54.00,USD,card\n1002,2026-12-01 10:00,1.00,USD,card\n");
        assertThat(openTypes()).as("a version that comes back after the correction is new evidence").contains("CONFLICTING_RECORD");
    }

    @Test
    void fillsInAPayoutIdThatArrivesLaterAndIgnoresAnOlderExport() {
        importFile("a.csv", PROCESSOR + "ch_1,charge,2026-12-01T16:00:00Z,1001,45.00,1.61,43.39,USD,\n");
        ImportView later = importFile("b.csv", PROCESSOR + "ch_1,charge,2026-12-01T16:00:00Z,1001,45.00,1.61,43.39,USD,po_7Hq2LmXc91\n");
        assertThat(later).extracting(ImportView::completed, ImportView::conflicting).containsExactly(1, 0);
        ImportView older = importFile("c.csv", PROCESSOR + "ch_1,charge,2026-12-01T16:00:00Z,1001,45.00,1.61,43.39,USD,\nch_2,charge,2026-12-01T17:00:00Z,1002,5.00,0,5.00,USD,\n");
        assertThat(older).extracting(ImportView::added, ImportView::known, ImportView::completed).containsExactly(1, 1, 0);
        assertThat(jdbc.queryForObject("select payout_ref from processor_entries where external_id = 'ch_1'", String.class)).isEqualTo("po_7Hq2LmXc91");
        assertThat(count("payouts")).as("the payout is known by its id until its report arrives").isEqualTo(1);
    }

    @Test
    void twoRowsThatFillTheSameBlankDifferentlyAreAConflict() {
        importFile("a.csv", PROCESSOR + "ch_1,charge,2026-12-01T16:00:00Z,1001,45.00,1.61,43.39,USD,\n");
        ImportView later = importFile("b.csv", PROCESSOR + "ch_1,charge,2026-12-01T16:00:00Z,1001,45.00,1.61,43.39,USD,po_1\n"
                + "ch_1,charge,2026-12-01T16:00:00Z,1001,45.00,1.61,43.39,USD,po_2\n");
        assertThat(later).extracting(ImportView::completed, ImportView::conflicting).containsExactly(1, 1);
        assertThat(jdbc.queryForObject("select payout_ref from processor_entries", String.class)).isEqualTo("po_1");
    }

    @Test
    void anEntryThatMovesToAnotherPayoutIsAConflictAndLeavesNoTraceOfTheOldPayout() {
        String row = "ch_1,charge,2026-12-01T16:00:00Z,1001,45.00,1.61,43.39,USD,";
        importFile("a.csv", PROCESSOR + row + "po_7Hq2LmXc91\n");
        importFile("b.csv", PROCESSOR + row + "po_9Kd4PwYt03\n");
        assertThat(openTypes()).contains("CONFLICTING_RECORD");
        assertThat(jdbc.queryForList("select external_id from payouts", String.class)).containsExactly("po_7Hq2LmXc91");

        importFile("bank.csv", BANK + "2026-12-03,EXAMPLEPAY PO9KD4PWYT03,,43.39,USD\n");
        review.useNewVersion(openDiscrepancy("CONFLICTING_RECORD"), "The processor moved it", "pat");
        runJobs();
        assertThat(jdbc.queryForList("select rule from match_groups where leg = 'SETTLEMENT'", String.class)).containsExactly("REFERENCE");
    }

    @Test
    void readsFeesWrittenAsNegativeAmounts() {
        importFile("a.csv", PROCESSOR + "ch_1,charge,2026-12-01T16:00:00Z,1001,45.00,-1.61,43.39,USD,\n"
                + "ch_2,charge,2026-12-01T16:00:00Z,1002,45.00,-1.61,46.61,USD,\n");
        assertThat(jdbc.queryForList("select fee_minor from processor_entries order by external_id", Long.class))
                .as("the net shows whether a negative fee is a cost or a rebate").containsExactly(161L, -161L);
    }

    @Test
    void reportsBadRowsWithTheirLineAndImportsTheRest() {
        ImportView view = importFile("sales.csv", "\ufeff" + SALES
                + "1001,2026-12-01 10:00,\"1,045.00\",USD,\"card\"\n"
                + "1002,01/12/2026,45.00,USD,card\n"
                + "1003,2026-12-01 10:00,45.005,USD,card\n"
                + "1004,2026-12-01 10:00,(45.00),USD,card\n"
                + "1005,2026-12-01 10:00,45.00,USX,card\n"
                + ",2026-12-01 10:00,45.00,USD,card\n"
                + "1007,2026-12-01 10:00,45.00,USD\n"
                + "1008,2026-02-30 10:00,45.00,USD,card\n"
                + "1009,2026-12-01 10:00,45.00,USD,\"multi\nline\"\n"
                + "1010,2026-12-01 10:00,45.00,USD,\"open\n"
                + "1011,2026-12-01 10:00,45.00,JPY,card\n");
        assertThat(view.rejected()).isEqualTo(8);
        assertThat(view.added()).as("reading goes on after the row with the open quote").isEqualTo(3);
        Map<Integer, String> notes = importQueries.notes(view.id()).stream().collect(Collectors.toMap(NoteView::line, NoteView::message));
        assertThat(notes.get(3)).contains("\"01/12/2026\" does not match");
        assertThat(notes.get(4)).contains("45.005 cannot be expressed in USD");
        assertThat(notes.get(5)).contains("more than zero");
        assertThat(notes.get(6)).contains("Unknown currency code \"USX\"");
        assertThat(notes.get(7)).isEqualTo("Order number is empty");
        assertThat(notes.get(8)).isEqualTo("The row has 4 fields, but the header has 5");
        assertThat(notes.get(9)).contains("2026-02-30");
        assertThat(notes.get(12)).as("line numbers count the line break inside row 10").isEqualTo("A quoted field is never closed");
        assertThat(recordedAmount()).isEqualTo(104500);
    }

    @Test
    void anOpenQuoteCostsOneRowEvenIfLaterRowsAreQuoted() {
        String rows = IntStream.rangeClosed(1001, 1012).mapToObj(order -> order + ",2026-12-01 10:00,45.00,USD,"
                + (order == 1003 ? "\"card" : order == 1009 ? "\"gift, card\"" : "card") + "\n").collect(Collectors.joining());
        ImportView view = importFile("sales.csv", SALES + rows);
        assertThat(view).extracting(ImportView::added, ImportView::rejected).containsExactly(11, 1);
        assertThat(importQueries.notes(view.id())).extracting(NoteView::line).containsExactly(4);
    }

    @Test
    void rejectsAmountsSoLargeThatSumsWouldOverflow() {
        ImportView view = importFile("sales.csv", SALES + "1001,2026-12-01 10:00,92233720368547758.07,USD,card\n"
                + "1002,2026-12-01 10:00,99999999999999999999.00,USD,card\n1003,2026-12-01 10:00,1000000000000.00,USD,card\n");
        assertThat(view).extracting(ImportView::added, ImportView::rejected).containsExactly(1, 2);
        assertThat(importQueries.notes(view.id())).extracting(NoteView::message).allMatch(message -> message.contains("too large"));
    }

    @Test
    void severalRowsMayCompleteOneRecordInTurn() {
        importFile("p.csv", "entry_id,type,created_at,gross,currency,payout_id\nch_1,charge,2026-12-01,50.00,USD,po_1\n");
        ImportView done = importFile("o.csv", "payout_id,initiated_on,amount,currency,bank_reference\npo_1,2026-12-02,50.00,USD,\n"
                + "po_1,2026-12-02,50.00,USD,TRACE0001\npo_1,2026-12-02,50.00,USD,TRACE0002\n");
        assertThat(jdbc.queryForObject("select bank_ref from payouts", String.class)).isEqualTo("TRACE0001");
        assertThat(done.completed()).isEqualTo(2);
        assertThat(done.conflicting()).isEqualTo(1);
    }

    @Test
    void readsNegativeFeesAsCostsIfEveryChargeHasThem() {
        importFile("p.csv", """
                entry_id,type,created_at,gross,fee,currency
                ch_1,charge,2026-12-01,100.00,-3.00,USD
                ch_2,charge,2026-12-01,50.00,0,USD
                rf_1,refund,2026-12-02,-100.00,1.00,USD
                """);
        assertThat(jdbc.queryForList("select external_id || ' ' || fee_minor || ' ' || net_minor from processor_entries order by 1", String.class))
                .containsExactly("ch_1 300 9700", "ch_2 0 5000", "rf_1 -100 -9900");
    }

    @Test
    void refusesToGuessWhatANegativeFeeMeansIfOtherChargesHavePositiveOnes() {
        ImportView done = importFile("p.csv", """
                entry_id,type,created_at,gross,fee,net,currency
                ch_1,charge,2026-12-01,100.00,3.00,,USD
                ch_2,charge,2026-12-01,50.00,-1.50,,USD
                ch_3,charge,2026-12-01,50.00,-1.50,48.50,USD
                ch_4,charge,2026-12-01,50.00,-1.50,51.50,USD
                """);
        assertThat(jdbc.queryForList("select external_id || ' ' || fee_minor || ' ' || net_minor from processor_entries order by 1", String.class))
                .containsExactly("ch_1 300 9700", "ch_3 150 4850", "ch_4 -150 5150");
        assertThat(importQueries.notes(done.id())).singleElement()
                .satisfies(note -> assertThat(note.message()).contains("fee is negative", "no net"));
    }

    @Test
    void aFileThatNamesNoCurrencyTakesTheOneFromTheSettings() {
        String bank = "booked_on,amount,description\n2026-12-01,-900.00,RENT\n";
        ImportView refused = importFile("bank.csv", bank);
        assertThat(refused.status()).isEqualTo("FAILED");
        assertThat(refused.failure()).contains("no currency column", "Settings");

        jdbc.update("update settings set default_currency = 'EUR'");
        assertThat(importFile("bank.csv", bank).added()).isEqualTo(1);
        importFile("sales.csv", "order_id,sold_at,amount,currency\n1001,2026-12-01,45.00,\n1002,2026-12-01,45.00,USD\n");
        assertThat(jdbc.queryForList("select currency from bank_lines union all select currency from sales order by 1", String.class))
                .containsExactly("EUR", "EUR", "USD");
    }

    @Test
    void aFileWithoutTheNeededColumnsFailsAsAWholeAndMayBeSentAgain() {
        FileFormat format = new FileFormat(null, ImportKind.SALES, "Till", ',', DecimalStyle.POINT, null, null, null, Map.of(Field.AMOUNT, "Grand total"));
        formats.add(format);
        long id = formats.all().getFirst().id();
        byte[] content = (SALES + "1001,2026-12-01 10:00,45.00,USD,card\n").getBytes(StandardCharsets.UTF_8);
        ImportView failed = importFile("a.csv", content, id);
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.failure()).contains("No column for amount (Grand total)", "The file has: order_id, sold_at, amount");
        assertThat(count("sales")).isZero();
        assertThat(imports.accept("a.csv", content, id, "pat").repeated()).isFalse();
    }

    @Test
    void refusesAFileOfUnknownKind() {
        assertThatThrownBy(() -> imports.accept("x.csv", "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8), null, "pat"))
                .hasMessageContaining("x.csv does not have the columns of a known file type");
        assertThatThrownBy(() -> imports.accept("x.csv", new byte[]{0, 1, 2, 3}, null, "pat")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void readsABankFileInItsOwnFormat() {
        formats.add(new FileFormat(null, ImportKind.BANK, "Hausbank", ';', DecimalStyle.COMMA, "dd.MM.yyyy", null, "EUR",
                Map.of(Field.BOOKED_ON, "Buchungstag", Field.DESCRIPTION, "Verwendungszweck", Field.AMOUNT, "Betrag")));
        byte[] content = "Buchungstag;Verwendungszweck;Betrag\n03.12.2026;Geb\u00fchr;-1.234,56\n".getBytes(Charset.forName("windows-1252"));
        ImportView view = importFile("umsatz.csv", content, formats.all().getFirst().id());
        assertThat(view.charset()).isEqualTo("windows-1252");
        assertThat(jdbc.queryForMap("select booked_on::text, amount_minor, currency, description from bank_lines"))
                .containsExactlyInAnyOrderEntriesOf(Map.of("booked_on", "2026-12-03", "amount_minor", -123456L, "currency", "EUR", "description", "Geb\u00fchr"));
    }

    @Test
    void aDatePatternWithYearsWrittenAsYIsStillStrict() {
        formats.add(new FileFormat(null, ImportKind.BANK, "US bank", ',', DecimalStyle.POINT, "MM/dd/yyyy", null, "USD", Map.of(Field.BOOKED_ON, "Date")));
        ImportView view = importFile("b.csv", "Date,description,amount\n02/28/2026,A,1.00\n02/30/2026,B,1.00\n".getBytes(StandardCharsets.UTF_8),
                formats.all().getFirst().id());
        assertThat(view).extracting(ImportView::added, ImportView::rejected).containsExactly(1, 1);
    }

    @Test
    void readsSeparateColumnsForMoneyInAndMoneyOut() {
        importFile("bank.csv", "booked_on,description,credit,debit,currency\n2026-12-01,EXAMPLEPAY,10.00,,USD\n2026-12-02,RENT,0.00,7.50,USD\n2026-12-03,ODD,1.00,2.00,USD\n");
        assertThat(jdbc.queryForList("select amount_minor from bank_lines order by booked_on", Long.class)).containsExactly(1000L, -750L);
    }

    @Test
    void placesATimestampOnItsDateInTheBusinessZone() {
        importFile("p.csv", PROCESSOR + "ch_1,charge,2026-12-02T03:30:00Z,1001,45.00,1.61,43.39,USD,\n");
        assertThat(jdbc.queryForObject("select occurred_on::text from processor_entries", String.class)).isEqualTo("2026-12-01");
    }

    @Test
    void treatsRefundsTheSameWhicheverSignTheFileUses() {
        importFile("p.csv", PROCESSOR + "re_1,refund,2026-12-02,1001,45.00,0,45.00,USD,\nre_2,refund,2026-12-02,1002,-45.00,0,-45.00,USD,\npo_1,payout,2026-12-02,,-90.00,0,-90.00,USD,\n");
        assertThat(jdbc.queryForList("select net_minor from processor_entries", Long.class)).containsExactly(-4500L, -4500L);
    }

    @Test
    void readsTheReturnedFeeOfARefundTheSameWhicheverSignTheFileUses() {
        String charges = "ch_1,charge,2026-12-01,1001,100.00,3.20,96.80,USD,\nch_2,charge,2026-12-01,1002,50.00,1.75,48.25,USD,\n";
        importFile("p.csv", PROCESSOR + charges + "re_1,refund,2026-12-02,1002,50.00,1.75,48.25,USD,\nre_2,refund,2026-12-02,1002,-50.00,-1.75,-48.25,USD,\n"
                + "re_3,refund,2026-12-02,1002,50.00,1.75,51.75,USD,\n");
        assertThat(jdbc.queryForList("select fee_minor from processor_entries where type = 'REFUND' order by external_id", Long.class))
                .as("the net shows whether the fee came back or was charged on top").containsExactly(-175L, -175L, 175L);
        assertThat(openTypes()).doesNotContain("ENTRY_INCONSISTENT");
    }

    @Test
    void simultaneousOverlappingImportsNeitherDuplicateNorDeadlock() throws Exception {
        for (int file = 0; file < 4; file++) {
            int offset = file * 200;
            boolean forwards = file % 2 == 0;
            String rows = IntStream.range(0, 1000).map(i -> forwards ? offset + i : offset + 999 - i).mapToObj(i -> i + ",2026-12-01 10:00,45.00,USD,card\n")
                    .collect(Collectors.joining());
            imports.accept(file + ".csv", (SALES + rows).getBytes(StandardCharsets.UTF_8), null, "pat");
        }
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Callable<Boolean>> workers = List.of(worker::runNext, worker::runNext, worker::runNext, worker::runNext);
            for (var result : pool.invokeAll(workers)) {
                assertThat(result.get()).isTrue();
            }
        }
        runJobs();
        assertThat(count("sales")).isEqualTo(1600);
        assertThat(jdbc.queryForObject("select sum(rows_new) from imports", Integer.class)).isEqualTo(1600);
    }

    private long recordedAmount() {
        return jdbc.queryForObject("select amount_minor from sales where external_id = '1001'", Long.class);
    }
}
