package io.github.mislam09.settlement.web;

import io.github.mislam09.settlement.imports.Field;
import io.github.mislam09.settlement.imports.FileFormat;
import io.github.mislam09.settlement.imports.FileFormatStore;
import io.github.mislam09.settlement.imports.ImportKind;
import io.github.mislam09.settlement.money.AmountParser.DecimalStyle;
import io.github.mislam09.settlement.money.Money;
import io.github.mislam09.settlement.settings.Settings;
import io.github.mislam09.settlement.settings.SettingsStore;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
class SettingsController {

    private final SettingsStore store;
    private final FileFormatStore formats;

    SettingsController(SettingsStore store, FileFormatStore formats) {
        this.store = store;
        this.formats = formats;
    }

    @GetMapping("/settings")
    String show(Model model) {
        model.addAttribute("settings", store.get());
        return "settings";
    }

    @PostMapping("/settings")
    String save(@RequestParam String zone, @RequestParam(required = false) String defaultCurrency,
                @RequestParam int settlementDays, @RequestParam int payoutDays, @RequestParam int saleWindowMinutes,
                @RequestParam(required = false) String bankDescriptors, @RequestParam(required = false) String offlineTenders,
                @RequestParam(required = false) String holidays, RedirectAttributes redirect) {
        try {
            store.update(new Settings(ZoneId.of(zone), currency(defaultCurrency), between(0, 15, settlementDays, "Days until a deposit"),
                    between(0, 60, payoutDays, "Days until a payout"), between(0, 1440, saleWindowMinutes, "Minutes between sale and charge"),
                    list(bankDescriptors), list(offlineTenders), list(holidays).stream().map(LocalDate::parse).distinct().toList()));
            redirect.addFlashAttribute("notice", "Saved. Everything is being reconciled again with the new settings.");
        } catch (DateTimeException | IllegalArgumentException e) {
            redirect.addFlashAttribute("problem", "Nothing was saved. " + e.getMessage());
        }
        return "redirect:/settings";
    }

    @GetMapping("/formats")
    String formats(@RequestParam(defaultValue = "BANK") ImportKind kind, Model model) {
        model.addAttribute("kind", kind);
        model.addAttribute("kinds", ImportKind.values());
        model.addAttribute("formats", formats.all());
        return "formats";
    }

    @PostMapping("/formats")
    String addFormat(@RequestParam ImportKind kind, @RequestParam(required = false) String name, @RequestParam String delimiter,
                     @RequestParam DecimalStyle decimalStyle, @RequestParam(required = false) String datePattern,
                     @RequestParam(required = false) String zone, @RequestParam(required = false) String defaultCurrency,
                     @RequestParam Map<String, String> all, RedirectAttributes redirect) {
        Map<Field, String> columns = new EnumMap<>(Field.class);
        for (Field field : kind.fields()) {
            String column = all.get("column." + field.name());
            if (column != null && !column.isBlank()) {
                columns.put(field, column.strip());
            }
        }
        try {
            formats.add(new FileFormat(null, kind, name == null ? "" : name, delimiter.equals("tab") ? '\t' : delimiter.charAt(0), decimalStyle,
                    datePattern, zone == null ? null : ZoneId.of(zone),
                    currency(defaultCurrency), columns));
            redirect.addFlashAttribute("notice", "Saved. Choose this format when you import a file.");
        } catch (DateTimeException | IllegalArgumentException e) {
            redirect.addFlashAttribute("problem", "Nothing was saved. " + e.getMessage());
        }
        return "redirect:/formats?kind=" + kind;
    }

    private static String currency(String code) {
        if (code == null) {
            return null;
        }
        String upper = code.toUpperCase(Locale.ROOT);
        Money.exponent(upper);
        return upper;
    }

    private static int between(int least, int most, int value, String what) {
        if (value < least || value > most) {
            throw new IllegalArgumentException(what + " must be from " + least + " to " + most + ".");
        }
        return value;
    }

    /** Items separated by commas or line breaks. */
    private static List<String> list(String text) {
        return text == null ? List.of() : Arrays.stream(text.split("[,\\n]")).map(String::strip).filter(item -> !item.isEmpty()).toList();
    }
}
