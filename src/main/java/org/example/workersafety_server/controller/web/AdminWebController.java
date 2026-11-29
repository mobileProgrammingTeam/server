package org.example.workersafety_server.controller.web;

import org.example.workersafety_server.entity.EventType;
import org.example.workersafety_server.exception.ApiException;
import org.example.workersafety_server.service.SafetyService;
import org.example.workersafety_server.service.WeatherService;
import org.springframework.security.core.Authentication;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import java.time.Instant;

@Controller
public class AdminWebController {
    private final SafetyService service;
    private final WeatherService weatherService;

    public AdminWebController(SafetyService service, WeatherService weatherService) {
        this.service = service;
        this.weatherService = weatherService;
    }

    @GetMapping("/admin/login") public String login() { return "admin/login"; }
    @GetMapping("/admin/register") public String register() { return "redirect:/admin/workers#worker-create"; }
    @GetMapping("/admin/dashboard") public String dashboard(@RequestParam(required = false) String fragment,
                                                               HttpServletResponse response, Model model) {
        model.addAttribute("dashboard", service.dashboard());
        model.addAttribute("workersPage", service.adminWorkers(0, 10));
        model.addAttribute("zones", service.zones());
        model.addAttribute("workerStatus", service.workerStatusSummary());
        return fragmentView(fragment, "live", "admin/dashboard :: dashboardLive", "admin/dashboard", response);
    }
    @GetMapping("/admin/events") public String events(@RequestParam(required = false) Boolean processed,
                                                       @RequestParam(required = false) Long workerId,
                                                       @RequestParam(required = false) EventType eventType,
                                                       @RequestParam(defaultValue = "0") int page,
                                                       @RequestParam(required = false) String fragment,
                                                       HttpServletResponse response,
                                                       Model model) {
        var eventsPage = service.events(processed, workerId, eventType, page, 20);
        page = validPage(page, eventsPage.totalPages());
        if (page != eventsPage.page()) eventsPage = service.events(processed, workerId, eventType, page, 20);
        model.addAttribute("eventsPage", eventsPage);
        model.addAttribute("processed", processed == null ? "" : processed.toString());
        model.addAttribute("workerId", workerId == null ? "" : workerId);
        model.addAttribute("eventType", eventType == null ? "" : eventType.name());
        model.addAttribute("page", page);
        return fragmentView(fragment, "list", "admin/events :: eventList", "admin/events", response);
    }
    @GetMapping("/admin/events/{eventId}/detail") public String eventDetail(@PathVariable long eventId,
                                                                             HttpServletResponse response, Model model) {
        model.addAttribute("event", service.event(eventId));
        response.setHeader("Cache-Control", "no-store");
        return "admin/fragments :: eventDetail";
    }
    @GetMapping("/admin/workers") public String workers(@RequestParam(defaultValue = "0") int page,
                                                          @RequestParam(required = false) String fragment,
                                                          HttpServletResponse response,
                                                          Model model) {
        var workersPage = service.adminWorkers(page, 20);
        page = validPage(page, workersPage.totalPages());
        if (page != workersPage.page()) workersPage = service.adminWorkers(page, 20);
        model.addAttribute("workersPage", workersPage);
        model.addAttribute("zones", service.zones());
        model.addAttribute("page", page);
        return fragmentView(fragment, "list", "admin/workers :: workerList", "admin/workers", response);
    }
    @GetMapping("/admin/workers/{workerId}") public String worker(@PathVariable long workerId,
                                                                    @RequestParam(defaultValue = "0") int page,
                                                                    @RequestParam(required = false) String fragment,
                                                                    HttpServletResponse response,
                                                                    Model model) {
        model.addAttribute("worker", service.adminWorker(workerId));
        var eventsPage = service.events(null, workerId, null, page, 20);
        page = validPage(page, eventsPage.totalPages());
        if (page != eventsPage.page()) eventsPage = service.events(null, workerId, null, page, 20);
        model.addAttribute("eventsPage", eventsPage);
        model.addAttribute("page", page);
        return fragmentView(fragment, "live", "admin/worker-detail :: workerDetailLive", "admin/worker-detail", response);
    }
    @GetMapping("/admin/alerts") public String alerts(@RequestParam(required = false) String fragment,
                                                        HttpServletResponse response, Model model) {
        model.addAttribute("eventsPage", service.events(false, null, null, 0, 20));
        model.addAttribute("workerStatus", service.workerStatusSummary());
        return fragmentView(fragment, "list", "admin/alerts :: alertList", "admin/alerts", response);
    }
    @GetMapping("/admin/zones") public String zones(Model model) { model.addAttribute("zones", service.zones()); return "admin/zones"; }
    @GetMapping("/admin/zones/{zoneId}") public String zone(@PathVariable long zoneId, Model model) {
        var zone=service.zone(zoneId); if(zone==null)throw ApiException.notFound("ZONE_NOT_FOUND","구역을 찾을 수 없습니다.");
        model.addAttribute("zone",zone);model.addAttribute("workersPage",service.adminWorkers(0,100));return "admin/zone-detail";
    }
    @GetMapping("/admin/connectivity") public String connectivity(@RequestParam(required = false) String fragment,
                                                                    HttpServletResponse response, Model model) {
        model.addAttribute("workersPage", service.adminWorkers(0, 100));
        model.addAttribute("workerStatus", service.workerStatusSummary());
        return fragmentView(fragment, "live", "admin/connectivity :: connectivityLive", "admin/connectivity", response);
    }
    // Load weather for Thymeleaf and display a readable message if the provider fails.
    @GetMapping("/admin/weather") public String weather(Model model) {
        try {
            model.addAttribute("weather", weatherService.current());
        } catch (ApiException e) {
            model.addAttribute("weatherError", e.getMessage());
        }
        return "admin/weather";
    }
    @GetMapping("/admin/reports") public String reports(@RequestParam(defaultValue = "0") int page,
                                                          @RequestParam(required = false) String q,
                                                          @RequestParam(required = false) Instant from,
                                                          @RequestParam(required = false) Instant to,
                                                          @RequestParam(required = false) String fragment,
                                                          HttpServletResponse response, Model model) {
        var eventsPage = service.reports(q, from, to, page, 20);
        page = validPage(page, eventsPage.totalPages());
        if (page != eventsPage.page()) eventsPage = service.reports(q, from, to, page, 20);
        model.addAttribute("eventsPage", eventsPage);
        model.addAttribute("dashboard", service.dashboard());
        model.addAttribute("page", page);
        model.addAttribute("q", q == null ? "" : q);
        model.addAttribute("from", from == null ? "" : from.toString());
        model.addAttribute("to", to == null ? "" : to.toString());
        return fragmentView(fragment, "live", "admin/reports :: reportLive", "admin/reports", response);
    }
    @GetMapping("/admin/settings") public String settings(Model model) {
        model.addAttribute("settings", service.operationsSettings());
        return "admin/settings";
    }
    @GetMapping("/admin/admins") public String admins(Authentication authentication, Model model) {
        model.addAttribute("adminLoginId", authentication.getName());
        model.addAttribute("admins", service.admins());
        return "admin/admins";
    }

    private int validPage(int requested, int totalPages) {
        return Math.min(requested, Math.max(totalPages - 1, 0));
    }

    private String fragmentView(String requested, String expected, String fragment, String page, HttpServletResponse response) {
        if (!expected.equals(requested)) return page;
        response.setHeader("Cache-Control", "no-store");
        return fragment;
    }
}
