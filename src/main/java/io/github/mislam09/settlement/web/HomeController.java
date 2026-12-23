package io.github.mislam09.settlement.web;

import io.github.mislam09.settlement.jobs.JobQueue;
import io.github.mislam09.settlement.jobs.JobStatus;
import java.util.Map;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
class HomeController {

    private final JobStatus status;
    private final JobQueue queue;

    HomeController(JobStatus status, JobQueue queue) {
        this.status = status;
        this.queue = queue;
    }

    @GetMapping("/")
    String home() {
        return "redirect:/review";
    }

    @GetMapping("/login")
    String login() {
        return "login";
    }

    /** Polled by the page while work is going on. */
    @GetMapping("/status")
    @ResponseBody
    Map<String, Object> status() {
        JobStatus.Status now = status.now();
        return Map.of("busy", now.busy(), "message", now.busy() ? now.message() : "");
    }

    @PostMapping("/reconcile")
    String reconcile(RedirectAttributes redirect) {
        queue.requestReconciliation();
        redirect.addFlashAttribute("notice", "Reconciliation has been queued.");
        return "redirect:/review";
    }
}
