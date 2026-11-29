package org.example.workersafety_server.controller.api;

import org.example.workersafety_server.dto.AdminUiModels.Weather;
import org.example.workersafety_server.service.WeatherService;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.security.core.Authentication;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.example.workersafety_server.service.SafetyService;
import org.springframework.http.ResponseEntity;

@RestController
@RequestMapping("/api/admin")
public class AdminDomainApiController {
    private final WeatherService weatherService;
    private final SafetyService safetyService;

    public AdminDomainApiController(WeatherService weatherService, SafetyService safetyService) {
        this.weatherService = weatherService;
        this.safetyService = safetyService;
    }

    @GetMapping("/weather/current")
    public Weather weather() {
        return weatherService.current();
    }

    public record NoticeRequest(@NotBlank @Size(max=500) String message) { }
    @GetMapping("/weather/notices")
    public java.util.List<SafetyService.WeatherNoticeSummary> notices(Authentication authentication,
            @org.springframework.web.bind.annotation.RequestParam(required=false) Long beforeNoticeId,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue="50") int size) {
        return safetyService.weatherNotices(authentication.getName(),beforeNoticeId,size);
    }
    @GetMapping("/weather/notices/unread-count")
    public java.util.Map<String,Integer> unreadNoticeCount(Authentication authentication) {
        return java.util.Map.of("unreadCount", safetyService.unreadWeatherNoticeCount(authentication.getName()));
    }
    @PostMapping("/weather/notices")
    public ResponseEntity<SafetyService.WeatherNoticeSummary> sendNotice(@Valid @RequestBody NoticeRequest request, Authentication authentication) {
        return ResponseEntity.status(201).body(safetyService.sendWeatherNotice(authentication.getName(),request.message()));
    }
    @PatchMapping("/weather/notices/{noticeId}/read")
    public SafetyService.WeatherNoticeSummary readNotice(@PathVariable long noticeId, Authentication authentication) {
        return safetyService.markWeatherNoticeRead(authentication.getName(),noticeId);
    }
}
