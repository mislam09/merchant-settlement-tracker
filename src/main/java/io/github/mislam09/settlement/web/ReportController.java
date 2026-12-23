package io.github.mislam09.settlement.web;

import io.github.mislam09.settlement.csv.CsvWriter;
import io.github.mislam09.settlement.money.Money;
import io.github.mislam09.settlement.report.PeriodReport;
import io.github.mislam09.settlement.report.PeriodReport.Statement;
import io.github.mislam09.settlement.report.ReportService;
import io.github.mislam09.settlement.review.ReviewQueries;
import io.github.mislam09.settlement.review.ReviewQueries.Filter;
import java.time.YearMonth;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.server.ResponseStatusException;

@Controller
class ReportController {

    private final ReportService reports;
    private final ReviewQueries review;
    private final Format format;

    ReportController(ReportService reports, ReviewQueries review, Format format) {
        this.reports = reports;
        this.review = review;
        this.format = format;
    }

    @GetMapping("/reports")
    String periods(Model model) {
        model.addAttribute("periods", reports.periods());
        return "reports";
    }

    @GetMapping("/reports/{month}/{currency}")
    String report(@PathVariable YearMonth month, @PathVariable String currency, Model model) {
        model.addAttribute("title", format.month(month) + ", " + currency);
        model.addAttribute("report", load(month, currency));
        model.addAttribute("items", review.all(new Filter(null, null, currency, month, null)).stream()
                .filter(item -> !item.status().equals("RESOLVED")).toList());
        return "report";
    }

    @GetMapping("/reports/{month}/{currency}.csv")
    ResponseEntity<byte[]> csv(@PathVariable YearMonth month, @PathVariable String currency) {
        PeriodReport report = load(month, currency);
        CsvWriter csv = new CsvWriter().row("section", "line", "amount", "currency");
        write(csv, "Processor to bank", report.settlement());
        write(csv, "Sales to processor", report.sales());
        csv.row("Left out", "Sales not paid through the processor (" + report.offlineSales().count() + ")", report.offlineSales().amount(), currency);
        csv.row("Left out", "Entries without a payout id (" + report.entriesWithoutPayoutId().count() + ")", report.entriesWithoutPayoutId().amount(), currency);
        csv.row("Left out", "Bank lines not from the processor (" + report.otherBankLines().count() + ")", report.otherBankLines().amount(), currency);
        return Downloads.csv("reconciliation-" + month + "-" + currency + ".csv", csv);
    }

    private static void write(CsvWriter csv, String section, Statement statement) {
        String currency = statement.opening().currency();
        csv.row(section, "Opening unreconciled", statement.opening(), currency);
        statement.activity().forEach(line -> csv.row(section, line.label(), line.amount(), currency));
        csv.row(section, "Closing unreconciled", statement.closing(), currency);
        statement.explained().forEach(line -> csv.row(section, "Of which: " + line.label(), line.amount(), currency));
        csv.row(section, "Out of balance", statement.outOfBalance(), currency);
    }

    private PeriodReport load(YearMonth month, String currency) {
        try {
            Money.exponent(currency);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
        }
        return reports.report(month, currency);
    }
}
