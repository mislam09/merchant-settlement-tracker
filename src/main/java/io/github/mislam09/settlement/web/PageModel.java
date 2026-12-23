package io.github.mislam09.settlement.web;

import io.github.mislam09.settlement.jobs.JobStatus;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.WebDataBinder;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.InitBinder;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.beans.propertyeditors.StringTrimmerEditor;

/** Adds what every page shows. */
@ControllerAdvice(annotations = Controller.class)
class PageModel {

    private final JobStatus jobs;

    PageModel(JobStatus jobs) {
        this.jobs = jobs;
    }

    @InitBinder
    void treatBlankAsAbsent(WebDataBinder binder) {
        binder.registerCustomEditor(String.class, new StringTrimmerEditor(true));
    }

    @ModelAttribute("path")
    String path(HttpServletRequest request) {
        return request.getServletPath();
    }

    @ModelAttribute("jobs")
    JobStatus.Status jobs(HttpServletRequest request) {
        return request.getUserPrincipal() == null || !request.getMethod().equals("GET") ? null : jobs.now();
    }
}
