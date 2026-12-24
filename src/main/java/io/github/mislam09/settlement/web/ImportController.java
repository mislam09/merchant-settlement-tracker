package io.github.mislam09.settlement.web;

import io.github.mislam09.settlement.csv.CsvWriter;
import io.github.mislam09.settlement.imports.FileFormatStore;
import io.github.mislam09.settlement.imports.ImportQueries;
import io.github.mislam09.settlement.imports.ImportQueries.NoteView;
import io.github.mislam09.settlement.imports.ImportService;
import io.github.mislam09.settlement.review.RemovalJob;
import io.github.mislam09.settlement.review.ReviewException;
import java.io.IOException;
import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
class ImportController {

    private final ImportService service;
    private final ImportQueries queries;
    private final FileFormatStore formats;
    private final RemovalJob removal;

    ImportController(ImportService service, ImportQueries queries, FileFormatStore formats, RemovalJob removal) {
        this.service = service;
        this.queries = queries;
        this.formats = formats;
        this.removal = removal;
    }

    @GetMapping("/imports")
    String list(Model model) {
        model.addAttribute("imports", queries.latest());
        model.addAttribute("formats", formats.all());
        model.addAttribute("covered", queries.coveredDates());
        return "imports";
    }

    @PostMapping("/imports")
    String upload(@RequestParam List<MultipartFile> files, @RequestParam(required = false) Long format, Principal user,
                  RedirectAttributes redirect) throws IOException {
        List<String> accepted = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        for (MultipartFile file : files) {
            String name = file.getOriginalFilename();
            if (file.isEmpty()) {
                problems.add(name == null || name.isBlank() ? "Choose at least one file." : name + " is empty.");
                continue;
            }
            try {
                ImportService.Receipt receipt = service.accept(name, file.getBytes(), format, user.getName());
                if (receipt.repeated()) {
                    notices.add(name + " was imported before, so nothing was changed.");
                    redirect.addFlashAttribute("keep", true);
                } else {
                    accepted.add(name);
                }
            } catch (IllegalArgumentException e) {
                problems.add(e.getMessage());
            }
        }
        if (!accepted.isEmpty()) {
            notices.addFirst(accepted.size() == 1 ? accepted.getFirst() + " is being imported." : accepted.size() + " files are being imported.");
        }
        if (!notices.isEmpty()) {
            redirect.addFlashAttribute("notice", String.join(" ", notices));
        }
        if (!problems.isEmpty()) {
            redirect.addFlashAttribute("problem", String.join(" ", problems));
        }
        return "redirect:/imports";
    }

    @GetMapping("/imports/{id}")
    String detail(@PathVariable long id, Model model) {
        model.addAttribute("import", queries.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND)));
        model.addAttribute("notes", queries.notes(id));
        return "import";
    }

    @PostMapping("/imports/{id}/remove")
    String remove(@PathVariable long id, Principal user, RedirectAttributes redirect) {
        try {
            removal.request(id, user.getName());
            redirect.addFlashAttribute("notice", "The import is being removed.");
        } catch (ReviewException e) {
            redirect.addFlashAttribute("problem", e.getMessage());
        }
        return "redirect:/imports/" + id;
    }

    @GetMapping("/imports/{id}/notes.csv")
    ResponseEntity<byte[]> notes(@PathVariable long id) {
        queries.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        CsvWriter csv = new CsvWriter().row("line", "outcome", "reason", "row");
        for (NoteView note : queries.notes(id)) {
            csv.row(note.line(), note.outcome().toLowerCase(Locale.ROOT), note.message(), note.raw());
        }
        return Downloads.csv("import-" + id + "-rows.csv", csv);
    }
}
