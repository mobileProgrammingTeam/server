package org.example.workersafety_server.controller.api;

import jakarta.validation.Valid;
import org.example.workersafety_server.dto.ApiModels.*;
import org.example.workersafety_server.entity.EventType;
import org.example.workersafety_server.service.SafetyService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.net.URI;
import java.time.Instant;

@RestController
@RequestMapping("/api/admin")
public class AdminApiController {
    private final SafetyService service;
    public AdminApiController(SafetyService service) { this.service = service; }

    public record OperationsSettingsRequest(@jakarta.validation.constraints.Min(1) @jakarta.validation.constraints.Max(60) int staleMinutes,
            @jakarta.validation.constraints.Min(2) @jakarta.validation.constraints.Max(240) int offlineMinutes,
            @jakarta.validation.constraints.Pattern(regexp="MEDIUM|HIGH|CRITICAL") String alertSeverity) { }

    @GetMapping("/settings")
    public SafetyService.OperationsSettings settings() { return service.operationsSettings(); }

    @PutMapping("/settings")
    public SafetyService.OperationsSettings updateSettings(@Valid @RequestBody OperationsSettingsRequest request) {
        return service.updateOperationsSettings(new SafetyService.OperationsSettings(
                request.staleMinutes(), request.offlineMinutes(), request.alertSeverity()));
    }

    public record ZoneRequest(@jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max=100) String name) { }
    public record ZoneAssignmentRequest(Long zoneId) { }
    @GetMapping("/zones") public java.util.List<SafetyService.ZoneSummary> zones(){return service.zones();}
    @PostMapping("/zones") public ResponseEntity<SafetyService.ZoneSummary> createZone(@Valid @RequestBody ZoneRequest request){return ResponseEntity.status(201).body(service.createZone(request.name()));}
    @GetMapping("/zones/{zoneId}") public SafetyService.ZoneSummary zone(@PathVariable long zoneId){return service.zone(zoneId);}
    @PatchMapping("/zones/{zoneId}") public SafetyService.ZoneSummary updateZone(@PathVariable long zoneId,@Valid @RequestBody ZoneRequest request){return service.updateZone(zoneId,request.name());}
    @DeleteMapping("/zones/{zoneId}") public ResponseEntity<Void> deleteZone(@PathVariable long zoneId){service.deleteZone(zoneId);return ResponseEntity.noContent().build();}
    @PatchMapping("/workers/{workerId}/zone") public ResponseEntity<Void> assignZone(@PathVariable long workerId,@RequestBody ZoneAssignmentRequest request){service.assignWorkerZone(workerId,request.zoneId());return ResponseEntity.noContent().build();}

    public record AdminCreateRequest(@jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max=80) String loginId,
            @jakarta.validation.constraints.Pattern(regexp="ADMIN|VIEWER") String role) { }
    public record RoleUpdateRequest(@jakarta.validation.constraints.Pattern(regexp="ADMIN|VIEWER") String role) { }
    public record EnabledUpdateRequest(Boolean enabled) { }

    @GetMapping("/admins")
    public java.util.List<SafetyService.AdminSummary> admins() { return service.admins(); }

    @PostMapping("/admins")
    public ResponseEntity<SafetyService.AdminCreated> createAdmin(@Valid @RequestBody AdminCreateRequest request) {
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore())
                .body(service.createAdmin(new SafetyService.AdminCreate(request.loginId(), request.role())));
    }

    @PatchMapping("/admins/{adminId}/role")
    public SafetyService.AdminSummary updateAdminRole(@PathVariable long adminId,
            @Valid @RequestBody RoleUpdateRequest request) { return service.updateAdminRole(adminId, request.role()); }

    @PatchMapping("/admins/{adminId}/enabled")
    public SafetyService.AdminSummary updateAdminEnabled(@PathVariable long adminId,
            @Valid @RequestBody EnabledUpdateRequest request) {
        if (request.enabled() == null) throw org.example.workersafety_server.exception.ApiException.badRequest("활성 상태를 확인하세요.");
        return service.updateAdminEnabled(adminId, request.enabled());
    }

    @GetMapping("/events")
    public PageResponse<EventInfo> events(@RequestParam(required = false) Boolean processed,
                                          @RequestParam(required = false) Long workerId,
                                          @RequestParam(required = false) EventType eventType,
                                          @RequestParam(defaultValue = "0") int page,
                                          @RequestParam(defaultValue = "20") int size) {
        return service.events(processed, workerId, eventType, page, size);
    }
    @GetMapping("/events/{eventId}")
    public EventInfo event(@PathVariable long eventId) { return service.event(eventId); }
    @GetMapping("/reports")
    public PageResponse<EventInfo> reports(@RequestParam(required = false) String q,
            @RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        return service.reports(q, from, to, page, size);
    }
    @GetMapping("/reports/export")
    public void exportReports(@RequestParam(required = false) String q,
            @RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to,
            jakarta.servlet.http.HttpServletResponse response) throws java.io.IOException {
        response.setContentType("text/csv; charset=UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"safety-reports.csv\"");
        response.setHeader("Cache-Control", "no-store");
        var writer = response.getWriter();
        writer.write('\uFEFF');
        writer.write("event_id,processed_at,worker_id,worker_name,event_type,sender,processed_by,admin_memo\r\n");
        for (int page = 0; ; page++) {
            var results = service.reports(q, from, to, page, 100);
            for (EventInfo e : results.items()) {
                writer.write(csv(e.eventId()) + "," + csv(e.processedAt()) + "," + csv(e.workerId()) + ","
                        + csv(e.workerName()) + "," + csv(e.eventType()) + "," + csv(e.alertSender()) + ","
                        + csv(e.processedBy()) + "," + csv(e.adminMemo()) + "\r\n");
            }
            if (results.page() + 1 >= results.totalPages()) break;
        }
        writer.flush();
    }
    private static String csv(Object value) {
        String text = value == null ? "" : value.toString();
        if (text.matches("^[\\s\\u0000-\\u001f]*[=+\\-@].*")) text = "'" + text;
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }
    @PatchMapping("/events/{eventId}/process")
    public EventInfo process(@PathVariable long eventId, @Valid @RequestBody ProcessEventRequest request,
                             Authentication admin) {
        return service.processEvent(eventId, admin.getName(), request.adminMemo());
    }
    @PostMapping("/workers")
    public ResponseEntity<WorkerCreated> create(@Valid @RequestBody NewWorker request) {
        WorkerCreated created = service.createWorker(request);
        return ResponseEntity.created(URI.create("/api/admin/workers/" + created.workerId())).cacheControl(CacheControl.noStore()).body(created);
    }
    @GetMapping("/workers")
    public PageResponse<AdminWorkerInfo> workers(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return service.adminWorkers(page, size);
    }
    @GetMapping("/workers/{workerId}")
    public AdminWorkerInfo worker(@PathVariable long workerId) { return service.adminWorker(workerId); }
    // Added administrator deletion endpoint. Reuses account deactivation and token revocation.
    @DeleteMapping("/workers/{workerId}")
    public ResponseEntity<Void> delete(@PathVariable long workerId) {
        service.deleteWorker(workerId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/workers/{workerId}/reset-password")
    public ResponseEntity<WorkerCreated> reset(@PathVariable long workerId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.resetPassword(workerId));
    }
}
