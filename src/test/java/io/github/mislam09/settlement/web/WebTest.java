package io.github.mislam09.settlement.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.mislam09.settlement.IntegrationTest;
import io.github.mislam09.settlement.csv.CsvReader;
import jakarta.servlet.MultipartConfigElement;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

class WebTest extends IntegrationTest {

    private static final RequestPostProcessor PAT = user("pat");

    @Autowired
    private MultipartConfigElement upload;
    @Autowired
    private MockMvc web;

    @ParameterizedTest
    @ValueSource(strings = {"/", "/review", "/review.csv", "/review/1", "/matches", "/imports", "/reports", "/reports/2026-12/USD.csv", "/settings", "/status"})
    void showsNothingWithoutSigningIn(String path) throws Exception {
        web.perform(get(path)).andExpect(redirectedUrl("/login"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/review/1/accept", "/review/1/link", "/matches/1/break", "/imports", "/settings", "/reconcile", "/formats", "/logout"})
    void refusesChangesWithoutACsrfToken(String path) throws Exception {
        web.perform(post(path).with(PAT)).andExpect(status().isForbidden());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/review", "/matches", "/imports", "/reports", "/settings", "/formats", "/reports/2026-12/USD", "/review?month=2026-12&family=Missing&currency=USD&text=x",
            "/review?status=OPEN&family=&month=&currency=&text="})
    void everyPageWorksBeforeAnythingIsImported(String path) throws Exception {
        web.perform(get(path).with(PAT)).andExpect(status().isOk());
    }

    @Test
    void showsTextFromFilesAsTextEverywhere() throws Exception {
        String attack = "<script>alert(1)</script><img src=x onerror=alert(2)>\"'";
        String quoted = "\"" + attack.replace("\"", "\"\"") + "\"";
        String unquoted = "EXAMPLEPAY " + attack.replace("\"", "");
        importFile(attack + ".csv", "booked_on,description,reference,amount,currency\n2026-12-03," + unquoted + "," + quoted
                + ",15.00,USD\n2026-12-03," + quoted + ",,x,USD\n");
        importFile("p.csv", "payout_id,initiated_on,amount,currency\n" + quoted + ",2026-12-14,15.50,USD\n");
        importFile("s.csv", "order_id,sold_at,amount,currency,tender\n" + quoted + ",2026-12-03,15.50,USD," + quoted + "\n");
        importFile("c.csv", "entry_id,type,created_at,order_id,gross,fee,net,currency,payout_id\n" + quoted + ",charge,2026-12-14," + quoted
                + ",15.00,0,15.00,USD," + quoted + "\n");
        assertThat(openTypes()).isNotEmpty();
        List<String> pages = new ArrayList<>(List.of("/review", "/imports", "/reports", "/reports/2026-12/USD", "/matches", "/matches?leg=SALES"));
        jdbc.queryForList("select id from discrepancies", Long.class).forEach(id -> pages.add("/review/" + id));
        jdbc.queryForList("select id from match_groups", Long.class).forEach(id -> pages.add("/matches/" + id));
        jdbc.queryForList("select id from imports", Long.class).forEach(id -> pages.add("/imports/" + id));
        StringBuilder all = new StringBuilder();
        for (String page : pages) {
            all.append(web.perform(get(page).with(PAT)).andExpect(status().isOk())
                    .andExpect(header().string("Content-Security-Policy", containsString("default-src 'none'")))
                    .andReturn().getResponse().getContentAsString());
        }
        assertThat(all.toString()).doesNotContain("<script>alert", "<img src=x").contains("&lt;script&gt;alert(1)");
    }

    @Test
    void exportsNoCellThatASpreadsheetWouldRun() throws Exception {
        importFile("bank.csv", "booked_on,description,reference,amount,currency\n2026-12-01,RENT,,-5.00,USD\n2026-12-14,RENT,,-5.00,USD\n");
        importFile("p.csv", "payout_id,initiated_on,amount,currency\n=1+1,=cmd|x,5.00,USD\n\"=HYPERLINK(\"\"http://example.test\"\",\"\"x\"\")\",2026-12-01,15.50,USD\n");
        long payouts = jdbc.queryForObject("select id from imports where kind = 'PAYOUTS'", Long.class);
        List<String> cells = new ArrayList<>();
        for (String export : List.of("/review.csv", "/imports/" + payouts + "/notes.csv", "/reports/2026-12/USD.csv")) {
            byte[] content = web.perform(get(export).with(PAT)).andExpect(status().isOk())
                    .andExpect(header().string("Content-Disposition", containsString("attachment")))
                    .andReturn().getResponse().getContentAsByteArray();
            new CsvReader(CsvReader.decode(content).text(), ',').forEachRemaining(row -> cells.addAll(row.fields()));
        }
        assertThat(cells).contains("Payout never reached the bank", "15.50", "-15.50", "'=1+1,=cmd|x,5.00,USD");
        assertThat(cells).noneMatch(cell -> cell.matches("(?s)[=+@\\t\\r].*") || cell.matches("-.*[^0-9.].*"));
    }

    @Test
    void aPersonCanWorkThroughAnAmbiguity() throws Exception {
        importFile("p.csv", "payout_id,initiated_on,amount,currency\npo_7Hq2LmXc91,2026-12-01,150.00,USD\npo_9Kd4RtYw33,2026-12-01,150.00,USD\npo_StillOnItsWay1,2026-12-18,80.00,USD\n");
        importFile("b.csv", "booked_on,description,amount,currency\n2026-12-03,EXAMPLEPAY A,150.00,USD\n2026-12-03,EXAMPLEPAY B,140.00,USD\n2026-12-20,RENT,-1.00,USD\n");
        long id = openDiscrepancy("AMBIGUOUS_DEPOSIT");
        long payout = jdbc.queryForObject("select id from payouts where external_id = 'po_7Hq2LmXc91'", Long.class);
        long other = jdbc.queryForObject("select id from payouts where external_id = 'po_9Kd4RtYw33'", Long.class);
        long line = jdbc.queryForObject("select id from bank_lines where amount_minor = 15000", Long.class);
        long shorter = jdbc.queryForObject("select id from bank_lines where amount_minor = 14000", Long.class);
        web.perform(get("/review/" + id).with(PAT)).andExpect(content().string(containsString("Link by hand")))
                .andExpect(content().string(not(containsString("Settle as a group"))));

        MockHttpServletRequestBuilder link = post("/review/" + id + "/link").with(PAT).with(csrf()).param("leg", "SETTLEMENT")
                .param("record", "PAYOUT:" + payout, "BANK_LINE:" + line);
        web.perform(link).andExpect(redirectedUrl("/review/" + id)).andExpect(flash().attributeExists("problem"));
        web.perform(link.param("note", "Advice slip")).andExpect(redirectedUrl("/review/" + id)).andExpect(flash().attributeExists("notice"));
        runJobs();
        assertThat(openTypes()).containsExactly("MISSING_DEPOSIT", "UNEXPECTED_DEPOSIT");

        long missing = openDiscrepancy("MISSING_DEPOSIT");
        web.perform(post("/review/" + missing + "/link").with(PAT).with(csrf()).param("leg", "SETTLEMENT").param("note", "Short, says the bank")
                .param("record", "PAYOUT:" + other, "BANK_LINE:" + shorter)).andExpect(flash().attributeExists("notice"));
        runJobs();
        assertThat(openTypes()).containsExactly("SHORT_DEPOSIT");

        long shortfall = openDiscrepancy("SHORT_DEPOSIT");
        String seen = jdbc.queryForObject("select fingerprint from discrepancies where id = ?", String.class, shortfall);
        web.perform(post("/review/" + shortfall + "/accept").with(PAT).with(csrf()).param("seen", seen).param("note", "Wire fee"))
                .andExpect(flash().attributeExists("notice"));
        web.perform(get("/review").with(PAT)).andExpect(content().string(containsString("Everything is explained")));
        web.perform(get("/review?status=ACCEPTED").with(PAT)).andExpect(content().string(containsString("Deposit smaller than the payout")));
        web.perform(get("/review/" + shortfall).with(PAT)).andExpect(content().string(containsString("Wire fee")));
        web.perform(get("/reports/2026-12/USD").with(PAT)).andExpect(content().string(not(containsString("Out of balance by"))));
    }

    @Test
    void uploadsSeveralFilesAndReportsTheOnesItCannotUse() throws Exception {
        web.perform(multipart("/imports").file(file("a.csv", "order_id,sold_at,amount,currency\n1,2026-12-01,5.00,USD\n"))
                        .file(file("b.csv", "a,b\n1,2\n")).param("format", "").with(PAT).with(csrf()))
                .andExpect(redirectedUrlPattern("/imports*")).andExpect(flash().attribute("problem", containsString("b.csv")));
        runJobs();
        assertThat(count("sales")).isEqualTo(1);
        web.perform(get("/imports").with(PAT)).andExpect(content().string(containsString("a.csv")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/review/999999", "/matches/999999", "/imports/999999", "/imports/999999/notes.csv", "/nothing-here"})
    void saysSoWhenAPageDoesNotExist(String path) throws Exception {
        web.perform(get(path).with(PAT)).andExpect(status().isNotFound());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/review?month=yesterday", "/review/abc", "/reports/2026-13/USD", "/reports/2026-12/XXQ", "/matches?leg=NONE", "/review?status=%27"})
    void rejectsAddressesThatMakeNoSense(String path) throws Exception {
        web.perform(get(path).with(PAT)).andExpect(status().is4xxClientError());
    }

    @ParameterizedTest
    @ValueSource(strings = {"junk", "SALE:abc", "SHIP:1"})
    void rejectsARecordThatTheFormCannotHaveSent(String record) throws Exception {
        web.perform(post("/review/1/link").with(PAT).with(csrf()).param("leg", "SALES").param("record", record).param("note", "x"))
                .andExpect(status().isBadRequest());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/review", "/matches"})
    void aPageFarBeyondTheEndIsEmpty(String path) throws Exception {
        web.perform(get(path).param("page", String.valueOf(Integer.MAX_VALUE)).with(PAT)).andExpect(status().isOk());
    }

    @Test
    void anImportCanBeRemovedOnceAndItsReviewItemsStillOpen() throws Exception {
        importFile("p.csv", "payout_id,initiated_on,amount,currency\npo_7Hq2LmXc91,2026-12-01,150.00,USD\n");
        long bank = importFile("b.csv", "booked_on,description,amount,currency\n2026-12-01,EXAMPLEPAY,150.00,USD\n2026-12-01,EXAMPLEPAY,99.00,USD\n").id();
        long unexpected = openDiscrepancy("UNEXPECTED_DEPOSIT");
        web.perform(get("/imports/" + bank).with(PAT)).andExpect(content().string(containsString("Remove this import")));
        web.perform(post("/imports/" + bank + "/remove").with(PAT)).andExpect(status().isForbidden());
        web.perform(post("/imports/" + bank + "/remove").with(PAT).with(csrf())).andExpect(flash().attributeExists("notice"));
        web.perform(get("/imports/" + bank).with(PAT)).andExpect(content().string(containsString("Waiting to be removed")));
        web.perform(get("/imports").with(PAT)).andExpect(content().string(containsString("Removing an import")));
        web.perform(post("/imports/" + bank + "/remove").with(PAT).with(csrf())).andExpect(flash().attributeExists("problem"));
        runJobs();
        web.perform(get("/imports/" + bank).with(PAT)).andExpect(content().string(containsString("2 records were")))
                .andExpect(content().string(not(containsString("Remove this import"))));
        web.perform(get("/imports").with(PAT)).andExpect(content().string(containsString("Removed on")));
        web.perform(get("/review/" + unexpected).with(PAT)).andExpect(status().isOk());
    }

    @Test
    void offersEntriesForLinkingWithTheAmountThatTheirCounterpartShouldHave() throws Exception {
        importFile("c.csv", "entry_id,type,created_at,order_id,gross,fee,currency,payout_id\nch_1,charge,2026-12-01,,52.75,1.83,USD,\n"
                + "ch_2,charge,2026-12-18,1002,9.00,0,USD,\n");
        importFile("s.csv", "order_id,sold_at,amount,currency\n1001,2026-11-30,1.00,USD\n1002,2026-12-18,9.00,USD\n");
        assertThat(linkChoices("NOT_PAID_OUT")).as("the bank receives the net amount").contains("50.92 USD</span><span> net,");
        assertThat(linkChoices("CHARGE_WITHOUT_SALE")).as("the customer paid the gross amount").contains("52.75 USD</span>").doesNotContain("50.92 USD");
    }

    private String linkChoices(String type) throws Exception {
        String page = web.perform(get("/review/" + openDiscrepancy(type)).with(PAT)).andReturn().getResponse().getContentAsString();
        return page.substring(page.indexOf("Link by hand"));
    }

    @Test
    void aLargeTieCanBeSettledOnItsPage() throws Exception {
        StringBuilder sales = new StringBuilder("order_id,sold_at,amount,currency\n");
        StringBuilder charges = new StringBuilder("entry_id,type,created_at,gross,currency\n");
        for (int i = 0; i < 60; i++) {
            sales.append(1000 + i).append(",2026-12-03,4.50,USD\n");
            charges.append("ch_").append(i).append(",charge,2026-12-03,4.50,USD\n");
        }
        importFile("s.csv", sales.toString());
        importFile("c.csv", charges.toString());
        long tie = openDiscrepancy("AMBIGUOUS_CHARGE");
        String page = web.perform(get("/review/" + tie).with(PAT)).andReturn().getResponse().getContentAsString();
        assertThat(page).contains("Settle as a group").containsPattern("SALE:\\d+");
        assertThat(page.split("name=\"record\"", -1)).as("every record can be ticked").hasSize(121);
        String seen = jdbc.queryForObject("select fingerprint from discrepancies where id = ?", String.class, tie);
        web.perform(post("/review/" + tie + "/settle-as-group").with(PAT).with(csrf()).param("seen", seen)).andExpect(flash().attributeExists("problem"));
        web.perform(post("/review/" + tie + "/settle-as-group").with(PAT).with(csrf()).param("seen", seen).param("note", "One price"))
                .andExpect(flash().attributeExists("notice"));
        runJobs();
        assertThat(openTypes()).doesNotContain("AMBIGUOUS_CHARGE");
    }

    @Test
    void rejectsSettingsThatWouldBreakMatching() throws Exception {
        web.perform(post("/settings").with(PAT).with(csrf()).param("zone", "Mars/Base").param("settlementDays", "3").param("payoutDays", "5")
                .param("saleWindowMinutes", "15").param("bankDescriptors", "").param("offlineTenders", "cash").param("holidays", "2026-12-25"))
                .andExpect(flash().attributeExists("problem"));
        assertThat(jdbc.queryForObject("select business_zone from settings", String.class)).isEqualTo("America/Chicago");
    }

    @ParameterizedTest
    @CsvSource({"usd, notice, USD", "dollars, problem, "})
    void savesTheCurrencyForFilesThatNameNone(String entered, String answer, String saved) throws Exception {
        web.perform(post("/settings").with(PAT).with(csrf()).param("zone", "America/Chicago").param("settlementDays", "3").param("payoutDays", "5")
                .param("saleWindowMinutes", "15").param("defaultCurrency", entered)).andExpect(flash().attributeExists(answer));
        assertThat(jdbc.queryForObject("select default_currency from settings", String.class)).isEqualTo(saved);
    }

    @Test
    void saysThatEverythingIsExplainedWhenNothingWasEverWrong() throws Exception {
        web.perform(get("/review").with(PAT)).andExpect(content().string(containsString("Nothing to review yet")));
        importFile("s.csv", "order_id,sold_at,amount,currency\n1001,2026-12-01,45.00,USD\n");
        web.perform(get("/review").with(PAT)).andExpect(content().string(not(containsString("Nothing to review yet"))))
                .andExpect(content().string(containsString("Not imported yet: Processor entries, Payouts, Bank statement.")));
        importFile("c.csv", "entry_id,type,created_at,order_id,gross,fee,net,currency,payout_id\nch_1,charge,2026-12-01,1001,45.00,0,45.00,USD,po_7Hq2LmXc91\n");
        importFile("p.csv", "payout_id,initiated_on,amount,currency\npo_7Hq2LmXc91,2026-12-02,45.00,USD\n");
        importFile("b.csv", "booked_on,description,amount,currency\n2026-12-03,EXAMPLEPAY PO_7HQ2LMXC91,45.00,USD\n");
        assertThat(count("discrepancies")).isZero();
        web.perform(get("/review").with(PAT)).andExpect(content().string(containsString("Everything is explained")))
                .andExpect(content().string(not(containsString("Not imported yet"))));
        jobs.requestReconciliation();
        web.perform(get("/review").with(PAT)).andExpect(content().string(containsString("Not everything is reconciled yet")));
    }

    @Test
    void theCountsOfAReportLeadToTheMatchesBehindThem() throws Exception {
        importFile("p.csv", "payout_id,initiated_on,amount,currency\npo_7Hq2LmXc91,2026-11-10,45.00,USD\npo_9Kd4RtYw33,2026-12-10,46.00,USD\npo_3Zx8VbNm55,2026-12-10,47.00,EUR\n");
        importFile("b.csv", "booked_on,description,amount,currency\n2026-11-12,EXAMPLEPAY PO_7HQ2LMXC91,45.00,USD\n2026-12-11,EXAMPLEPAY PO_9KD4RTYW33,46.00,USD\n"
                + "2026-12-11,EXAMPLEPAY PO_3ZX8VBNM55,47.00,EUR\n");
        web.perform(get("/reports/2026-12/USD").with(PAT)).andExpect(content().string(
                containsString("/matches?leg=SETTLEMENT&amp;rule=REFERENCE&amp;month=2026-12&amp;currency=USD")));
        web.perform(get("/matches?leg=SETTLEMENT&rule=REFERENCE&month=2026-12&currency=USD").with(PAT))
                .andExpect(content().string(containsString("1 match<"))).andExpect(content().string(containsString("46.00 USD")))
                .andExpect(content().string(not(containsString("45.00 USD")))).andExpect(content().string(not(containsString("47.00 EUR"))))
                .andExpect(content().string(containsString("December 2026, USD")));
        web.perform(get("/matches?leg=SETTLEMENT&rule=REFERENCE").with(PAT)).andExpect(content().string(containsString("3 matches")));
    }

    @Test
    void saysWhichVersionOfARecordIsInUse() throws Exception {
        importFile("a.csv", "order_id,sold_at,amount,currency\n1001,2026-12-01,45.00,USD\n");
        importFile("b.csv", "order_id,sold_at,amount,currency\n1001,2026-12-01,55.00,USD\n");
        long id = openDiscrepancy("CONFLICTING_RECORD");
        web.perform(get("/review/" + id).with(PAT)).andExpect(content().string(containsString("The recorded version is still in use.")));
        web.perform(post("/review/" + id + "/use-new-version").with(PAT).with(csrf()).param("note", "Till was corrected"))
                .andExpect(flash().attributeExists("notice"));
        runJobs();
        web.perform(get("/review/" + id).with(PAT)).andExpect(content().string(not(containsString("still in use"))))
                .andExpect(content().string(containsString("The new version was put into use on ")));
    }

    @Test
    void settlingAsAGroupTwiceIsAnswered() throws Exception {
        importFile("s.csv", "order_id,sold_at,amount,currency\n1001,2026-12-03,4.50,USD\n1002,2026-12-03,4.50,USD\n");
        importFile("c.csv", "entry_id,type,created_at,gross,currency\nch_1,charge,2026-12-03,4.50,USD\nch_2,charge,2026-12-03,4.50,USD\n");
        long id = openDiscrepancy("AMBIGUOUS_CHARGE");
        String seen = jdbc.queryForObject("select fingerprint from discrepancies where id = ?", String.class, id);
        MockHttpServletRequestBuilder settle = post("/review/" + id + "/settle-as-group").with(PAT).with(csrf()).param("seen", seen).param("note", "Coffee");
        web.perform(settle).andExpect(flash().attributeExists("notice"));
        web.perform(settle).andExpect(redirectedUrl("/review/" + id)).andExpect(flash().attribute("problem", containsString("already linked by hand")));
        assertThat(count("manual_links")).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTC+9", "+05:30", "GMT-3", "Z"})
    void refusesATimeZoneThatIsNotAName(String zone) throws Exception {
        importFile("s.csv", "order_id,sold_at,amount,currency\n1001,2026-12-01T02:00:00Z,45.00,USD\n");
        web.perform(post("/settings").with(PAT).with(csrf()).param("zone", zone).param("settlementDays", "3").param("payoutDays", "5")
                .param("saleWindowMinutes", "15")).andExpect(flash().attribute("problem", containsString("America/Chicago")));
        assertThat(jdbc.queryForObject("select business_zone from settings", String.class)).isEqualTo("America/Chicago");
        assertThat(jdbc.queryForObject("select sold_on::text from sales", String.class)).isEqualTo("2026-11-30");
    }

    @Test
    void severalFilesOfTheAllowedSizeFitIntoOneUpload() {
        assertThat(upload.getMaxFileSize()).isEqualTo(25L << 20);
        assertThat(upload.getMaxRequestSize()).isGreaterThanOrEqualTo(8 * upload.getMaxFileSize());
    }

    /** The script does not reload a page with paragraphs of this kind, so that the messages can be read. */
    @Test
    void showsWhichFileWasRefusedWhileTheOthersAreImported() throws Exception {
        var answer = web.perform(multipart("/imports").file(file("a.csv", "order_id,sold_at,amount,currency\n1,2026-12-01,5.00,USD\n"))
                .file(file("bank-de.csv", "Buchungstag,Betrag\n1,2\n")).param("format", "").with(PAT).with(csrf())).andReturn();
        web.perform(get("/imports").with(PAT).flashAttrs(answer.getFlashMap())).andExpect(content().string(containsString("data-busy")))
                .andExpect(content().string(containsString("<p class=\"problem\" role=\"alert\">bank-de.csv does not")))
                .andExpect(content().string(not(containsString("data-keep"))));
        var repeated = web.perform(multipart("/imports").file(file("a.csv", "order_id,sold_at,amount,currency\n1,2026-12-01,5.00,USD\n"))
                .file(file("b.csv", "order_id,sold_at,amount,currency\n2,2026-12-01,5.00,USD\n")).param("format", "").with(PAT).with(csrf())).andReturn();
        web.perform(get("/imports").with(PAT).flashAttrs(repeated.getFlashMap())).andExpect(content().string(
                containsString("<p class=\"notice\" role=\"status\" data-keep=\"true\">b.csv is being imported. a.csv was imported before")));
    }

    private static MockMultipartFile file(String name, String content) throws IOException {
        return new MockMultipartFile("files", name, "text/csv", content.getBytes(StandardCharsets.UTF_8));
    }
}
