package io.github.mislam09.settlement.web;

import io.github.mislam09.settlement.csv.CsvWriter;
import io.github.mislam09.settlement.imports.ImportKind;
import io.github.mislam09.settlement.matching.DiscrepancyType;
import io.github.mislam09.settlement.matching.Leg;
import io.github.mislam09.settlement.matching.MatchRule;
import io.github.mislam09.settlement.matching.RecordKind;
import io.github.mislam09.settlement.matching.RecordRef;
import io.github.mislam09.settlement.review.ReviewException;
import io.github.mislam09.settlement.review.ReviewQueries;
import io.github.mislam09.settlement.review.ReviewQueries.Filter;
import io.github.mislam09.settlement.review.ReviewQueries.Item;
import io.github.mislam09.settlement.review.ReviewService;
import java.security.Principal;
import java.time.YearMonth;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
class ReviewController {

    /** Column headings that say who claims what, since "expected" and "actual" mean something else on each leg. */
    record Sides(String expected, String actual) {

        static Sides of(DiscrepancyType type, Leg leg) {
            return switch (type) {
                case PAYOUT_COMPOSITION -> new Sides("The entries say", "The payout says");
                case ENTRY_INCONSISTENT -> new Sides("Gross less fee", "Reported net");
                case OVER_REFUNDED -> new Sides("Charged", "Returned");
                case CONFLICTING_RECORD -> new Sides("Recorded", "New file");
                default -> of(leg);
            };
        }

        static Sides of(Leg leg) {
            return leg == Leg.SALES ? new Sides("The shop says", "The processor says")
                    : new Sides("The processor says", "The bank says");
        }
    }

    private static final Set<String> STATUSES = Set.of("OPEN", "ACCEPTED", "RESOLVED", "ALL");

    private final ReviewQueries queries;
    private final ReviewService service;

    ReviewController(ReviewQueries queries, ReviewService service) {
        this.queries = queries;
        this.service = service;
    }

    @GetMapping("/review")
    String queue(@RequestParam(defaultValue = "OPEN") String status, @RequestParam(required = false) String family,
                 @RequestParam(required = false) String currency, @RequestParam(required = false) YearMonth month,
                 @RequestParam(required = false) String text, @RequestParam(defaultValue = "1") int page, Model model) {
        Filter filter = filter(status, family, currency, month, text);
        model.addAttribute("filter", filter);
        model.addAttribute("status", status);
        model.addAttribute("page", queries.queue(filter, Math.max(page, 1)));
        model.addAttribute("families", queries.openByFamily());
        model.addAttribute("currencies", queries.currencies());
        model.addAttribute("months", queries.months());
        model.addAttribute("kindsNotImported", queries.kindsNotImported());
        model.addAttribute("nothingImported", queries.kindsNotImported().size() == ImportKind.values().length);
        return "review";
    }

    @GetMapping("/review.csv")
    ResponseEntity<byte[]> export(@RequestParam(defaultValue = "OPEN") String status, @RequestParam(required = false) String family,
                                  @RequestParam(required = false) String currency, @RequestParam(required = false) YearMonth month,
                                  @RequestParam(required = false) String text) {
        return Downloads.csv("discrepancies.csv", write(queries.all(filter(status, family, currency, month, text))));
    }

    static CsvWriter write(List<Item> items) {
        CsvWriter csv = new CsvWriter().row("id", "date", "problem", "status", "expected", "expected_currency", "actual",
                "actual_currency", "difference", "reason");
        items.forEach(item -> csv.row(item.id(), item.date(), item.type().title(), item.status().toLowerCase(Locale.ROOT),
                item.expected(), item.expected() == null ? null : item.expected().currency(), item.actual(),
                item.actual() == null ? null : item.actual().currency(), item.difference(), item.reason()));
        return csv;
    }

    private static Filter filter(String status, String family, String currency, YearMonth month, String text) {
        if (!STATUSES.contains(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return new Filter(status.equals("ALL") ? null : status, family, currency, month, text);
    }

    @GetMapping("/review/{id}")
    String detail(@PathVariable long id, Model model) {
        ReviewQueries.Detail detail = queries.detail(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        model.addAttribute("detail", detail);
        model.addAttribute("item", detail.item());
        model.addAttribute("sides", Sides.of(detail.item().type(), detail.item().leg()));
        model.addAttribute("linkSides", detail.item().leg() == Leg.SALES ? new Sides("Sales", "Charges") : new Sides("Payouts", "Bank lines"));
        return "discrepancy";
    }

    @PostMapping("/review/{id}/accept")
    String accept(@PathVariable long id, @RequestParam String seen, @RequestParam(required = false) String note, Principal user,
                  RedirectAttributes redirect) {
        return decide(id, redirect, "Accepted. The amount no longer counts as unreconciled.", () -> service.accept(id, seen, note, user.getName()));
    }

    @PostMapping("/review/{id}/reopen")
    String reopen(@PathVariable long id, @RequestParam(required = false) String note, Principal user, RedirectAttributes redirect) {
        return decide(id, redirect, "Reopened.", () -> service.reopen(id, note, user.getName()));
    }

    @PostMapping("/review/{id}/use-new-version")
    String useNewVersion(@PathVariable long id, @RequestParam(required = false) String note, Principal user, RedirectAttributes redirect) {
        attempt(redirect, () -> "The new version is now the recorded one." + (service.useNewVersion(id, note, user.getName())
                ? " It no longer fits the records it was linked to by hand, so that link has been removed." : ""));
        return "redirect:/review/" + id;
    }

    @PostMapping("/review/{id}/settle-as-group")
    String settleAsGroup(@PathVariable long id, @RequestParam String seen, @RequestParam(required = false) String note, Principal user,
                         RedirectAttributes redirect) {
        return decide(id, redirect, "Settled as a group. The result appears once reconciliation has run.",
                () -> service.settleAsGroup(id, seen, note, user.getName()));
    }

    @PostMapping("/review/{id}/link")
    String link(@PathVariable long id, @RequestParam Leg leg, @RequestParam(required = false) List<String> record,
                @RequestParam(required = false) String note, Principal user, RedirectAttributes redirect) {
        List<RecordRef> refs = record == null ? List.of() : record.stream().map(ReviewController::parseRef).toList();
        return decide(id, redirect, "Linked. The result appears once reconciliation has run.",
                () -> service.link(id, leg, refs, note, user.getName()));
    }

    private static RecordRef parseRef(String text) {
        String[] parts = text.split(":", 2);
        try {
            return new RecordRef(RecordKind.valueOf(parts[0]), Long.parseLong(parts[parts.length - 1]));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Not a record: " + text, e);
        }
    }

    private static String decide(long id, RedirectAttributes redirect, String success, Runnable decision) {
        attempt(redirect, () -> {
            decision.run();
            return success;
        });
        return "redirect:/review/" + id;
    }

    /** @param decision returns what to tell the person once it has been carried out */
    private static void attempt(RedirectAttributes redirect, Supplier<String> decision) {
        try {
            redirect.addFlashAttribute("notice", decision.get());
        } catch (ReviewException e) {
            redirect.addFlashAttribute("problem", e.getMessage());
        }
    }

    @GetMapping("/matches")
    String matches(@RequestParam(defaultValue = "SETTLEMENT") Leg leg, @RequestParam(required = false) MatchRule rule,
                   @RequestParam(required = false) YearMonth month, @RequestParam(required = false) String currency,
                   @RequestParam(defaultValue = "1") int page, Model model) {
        model.addAttribute("leg", leg);
        model.addAttribute("rule", rule);
        model.addAttribute("rules", queries.matchesByRule(leg, month, currency));
        model.addAttribute("month", month);
        model.addAttribute("currency", currency);
        model.addAttribute("page", queries.matches(leg, rule, month, currency, Math.max(page, 1)));
        model.addAttribute("sides", Sides.of(leg));
        return "matches";
    }

    @GetMapping("/matches/{id}")
    String match(@PathVariable long id, Model model) {
        ReviewQueries.GroupDetail detail = queries.match(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        model.addAttribute("detail", detail);
        model.addAttribute("group", detail.group());
        model.addAttribute("sides", Sides.of(detail.group().leg()));
        return "match";
    }

    @PostMapping("/matches/{id}/break")
    String breakMatch(@PathVariable long id, @RequestParam(required = false) String note, @RequestParam Leg leg, Principal user,
                      RedirectAttributes redirect) {
        attempt(redirect, () -> {
            service.breakMatch(id, note, user.getName());
            return "The match has been undone. The result appears once reconciliation has run.";
        });
        return "redirect:/matches?leg=" + leg;
    }
}
