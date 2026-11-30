package org.example.workersafety_server.service;

import jakarta.annotation.PostConstruct;
import org.example.workersafety_server.dto.ApiModels.*;
import org.example.workersafety_server.entity.*;
import org.example.workersafety_server.exception.ApiException;
import org.example.workersafety_server.repository.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.*;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.example.workersafety_server.service.event.AdminDataChangedEvent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.io.IOException;
import java.io.Writer;

@Service
public class SafetyService {
    private final AccountRepository accounts;
    private final WorkerProfileRepository workers;
    private final SafetyEventRepository events;
    private final MobileTokenRepository tokens;
    private final PasswordEncoder encoder;
    private final Clock clock;
    private final Duration tokenTtl;
    private final TransactionTemplate transactions;
    private final ApplicationEventPublisher eventPublisher;
    private final SecureRandom random = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final AdminEventStreamHub adminEventStreamHub;
    private final AdminSessionRegistry adminSessionRegistry;

    @Autowired
    public SafetyService(AccountRepository accounts, WorkerProfileRepository workers, SafetyEventRepository events,
                         MobileTokenRepository tokens, PasswordEncoder encoder, Clock clock, TransactionTemplate transactions,
                         @Value("${app.token-ttl:PT12H}") Duration tokenTtl, ApplicationEventPublisher eventPublisher,
                         JdbcTemplate jdbc, AdminEventStreamHub adminEventStreamHub, AdminSessionRegistry adminSessionRegistry) {
        this.accounts = accounts; this.workers = workers; this.events = events; this.tokens = tokens;
        this.encoder = encoder; this.clock = clock; this.transactions = transactions; this.tokenTtl = tokenTtl; this.eventPublisher = eventPublisher;
        this.jdbc = jdbc; this.adminEventStreamHub = adminEventStreamHub;
        this.adminSessionRegistry = adminSessionRegistry;
    }

    public SafetyService(AccountRepository accounts, WorkerProfileRepository workers, SafetyEventRepository events,
                         MobileTokenRepository tokens, PasswordEncoder encoder, Clock clock, TransactionTemplate transactions,
                         Duration tokenTtl, ApplicationEventPublisher eventPublisher, JdbcTemplate jdbc) {
        this(accounts, workers, events, tokens, encoder, clock, transactions, tokenTtl, eventPublisher, jdbc, null, null);
    }

    @PostConstruct
    void validateConfiguration() {
        if (tokenTtl.compareTo(Duration.ofMillis(1)) < 0) throw new IllegalStateException("MOBILE_TOKEN_TTL must be at least 1ms");
    }

    public void bootstrap(String loginId, String password) {
        transactions.executeWithoutResult(status -> {
                if (accounts.existsByRole(Role.ADMIN)) {
                    if (!accounts.existsByRoleAndEnabledTrue(Role.ADMIN)) throw new IllegalStateException("No active administrator account exists");
                    return;
                }
                if (loginId == null || loginId.isBlank() || password == null || password.isBlank())
                    throw new IllegalStateException("ADMIN_LOGIN_ID and ADMIN_INITIAL_PASSWORD are required to create the first administrator");
                validatePassword(password);
                Account account = new Account();
                account.setAdminLoginId(loginId.trim()); account.setPasswordHash(encoder.encode(password));
                account.setRole(Role.ADMIN); account.setEnabled(true); account.setCreatedAt(now()); account.setUpdatedAt(now());
                accounts.save(account);
        });
    }

    @Transactional
    public WorkerCreated createWorker(NewWorker request) {
        String password = "0000";
        Account account = new Account();
        account.setRole(Role.WORKER); account.setEnabled(true); account.setPasswordHash(encoder.encode(password));
        account.setCreatedAt(now()); account.setUpdatedAt(now());
        try { accounts.saveAndFlush(account); }
        catch (DataIntegrityViolationException ex) {
            throw ApiException.conflict("ADMIN_LOGIN_ID_EXISTS", "이미 사용 중인 관리자 ID입니다.");
        }
        WorkerProfile profile = new WorkerProfile();
        profile.setAccount(account); profile.setWorkerName(request.workerName().trim());
        profile.setSex(request.sex()); profile.setAge(request.age());
        workers.saveAndFlush(profile);
        eventPublisher.publishEvent(AdminDataChangedEvent.worker("worker-created", account.getId()));
        return new WorkerCreated(account.getId(), password);
    }

    public TokenResponse login(Login request) {
        TokenResponse result = transactions.execute(status -> {
                Account account = accounts.findByIdForUpdate(request.workerId()).orElseThrow(ApiException::unauthorized);
                if (account.getRole() != Role.WORKER || !account.isEnabled() || account.getDeletedAt() != null) throw ApiException.unauthorized();
                if (account.getLoginLockedAt() != null) return null;
                if (!matchesPassword(request.password(), account.getPasswordHash())) {
                    account.setFailedLoginCount(account.getFailedLoginCount() + 1);
                    if (account.getFailedLoginCount() >= 6) {
                        account.setLoginLockedAt(now());
                        tokens.revokeAll(account.getId(), now());
                        eventPublisher.publishEvent(AdminDataChangedEvent.worker("worker-status-changed", account.getId()));
                    }
                    return null;
                }
                account.setFailedLoginCount(0);
                String raw = randomString(32);
                Instant issued = now();
                MobileToken token = new MobileToken();
                token.setTokenHash(hash(raw)); token.setAccount(account); token.setIssuedAt(issued); token.setExpiresAt(issued.plus(tokenTtl));
                tokens.save(token);
                return new TokenResponse(raw, "Bearer", token.getExpiresAt());
            });
        if (result == null) throw ApiException.unauthorized();
        return result;
    }

    @Transactional(readOnly = true)
    public Long authenticate(String rawToken) {
        if (rawToken == null || rawToken.length() > 256 || rawToken.isBlank()) return null;
        return tokens.findById(hash(rawToken)).filter(t -> t.getRevokedAt() == null && t.getExpiresAt().isAfter(now()))
                .filter(t -> t.getAccount().isEnabled() && t.getAccount().getDeletedAt() == null
                        && t.getAccount().getLoginLockedAt() == null && t.getAccount().getRole() == Role.WORKER)
                .map(t -> t.getAccount().getId()).orElse(null);
    }

    @Transactional
    public void logout(String rawToken) { tokens.revoke(hash(rawToken), now()); }

    @Transactional(readOnly = true)
    public java.util.List<AdminSummary> admins() {
        return accounts.findAllByRoleInOrderById(Set.of(Role.ADMIN, Role.VIEWER)).stream()
                .map(a -> new AdminSummary(a.getId(), a.getAdminLoginId(), a.getRole().name(),
                        a.isEnabled() && a.getDeletedAt() == null, a.getCreatedAt()))
                .toList();
    }

    @Transactional
    public AdminCreated createAdmin(AdminCreate request) {
        if (accounts.findByAdminLoginIdAndRole(request.loginId().trim(), Role.ADMIN).isPresent()
                || accounts.findByAdminLoginIdAndRole(request.loginId().trim(), Role.VIEWER).isPresent())
            throw ApiException.conflict("ADMIN_LOGIN_ID_EXISTS", "이미 사용 중인 관리자 ID입니다.");
        String password = randomString(18);
        Account account = new Account();
        account.setAdminLoginId(request.loginId().trim());
        account.setPasswordHash(encoder.encode(password));
        account.setRole(Role.valueOf(request.role())); account.setEnabled(true);
        account.setMustChangePassword(true);
        account.setCreatedAt(now()); account.setUpdatedAt(now());
        accounts.saveAndFlush(account);
        return new AdminCreated(account.getId(), account.getAdminLoginId(), password);
    }

    public record AdminCreate(String loginId, String role) { }

    @Transactional
    public AdminSummary updateAdminRole(long id, String role) {
        var locked = accounts.lockAllByRoles(Set.of(Role.ADMIN, Role.VIEWER));
        Account account = locked.stream().filter(a -> a.getId() == id).findFirst()
                .orElseThrow(() -> ApiException.notFound("ADMIN_NOT_FOUND", "관리자 계정을 찾을 수 없습니다."));
        Role next = Role.valueOf(role);
        if (account.getRole() == Role.ADMIN && next != Role.ADMIN && accounts.countByRoleAndEnabledTrue(Role.ADMIN) <= 1)
            throw ApiException.conflict("LAST_ACTIVE_ADMIN", "마지막 활성 관리자의 권한을 낮출 수 없습니다.");
        account.setRole(next); account.setUpdatedAt(now());
        closeAdminStreams(account.getAdminLoginId());
        return adminSummary(account);
    }

    @Transactional
    public AdminSummary updateAdminEnabled(long id, boolean enabled) {
        var locked = accounts.lockAllByRoles(Set.of(Role.ADMIN, Role.VIEWER));
        Account account = locked.stream().filter(a -> a.getId() == id).findFirst()
                .orElseThrow(() -> ApiException.notFound("ADMIN_NOT_FOUND", "관리자 계정을 찾을 수 없습니다."));
        if (!enabled && account.getRole() == Role.ADMIN && account.isEnabled()
                && account.getDeletedAt() == null && accounts.countByRoleAndEnabledTrue(Role.ADMIN) <= 1)
            throw ApiException.conflict("LAST_ACTIVE_ADMIN", "마지막 활성 관리자를 비활성화할 수 없습니다.");
        account.setEnabled(enabled); account.setDeletedAt(enabled ? null : now()); account.setUpdatedAt(now());
        closeAdminStreams(account.getAdminLoginId());
        return adminSummary(account);
    }

    private AdminSummary adminSummary(Account a) {
        return new AdminSummary(a.getId(), a.getAdminLoginId(), a.getRole().name(),
                a.isEnabled() && a.getDeletedAt() == null, a.getCreatedAt());
    }

    @Transactional(readOnly = true)
    public WorkerInfo worker(long id) { return workerInfo(activeProfile(id)); }

    @Transactional(readOnly = true)
    public PageResponse<WorkerInfo> workers(int page, int size) {
        return response(workers.findAll(pageable(page, size, Sort.by("id"))).map(this::workerInfo));
    }

    @Transactional
    public WorkerInfo updateProfile(long id, Map<String, Object> changes) {
        if (changes.isEmpty() || !Set.of("workerName", "sex", "age").containsAll(changes.keySet()) || changes.containsValue(null))
            throw ApiException.badRequest("수정할 개인정보를 확인하세요.");
        Account account = accounts.findByIdForUpdate(id)
                .filter(a -> a.getRole() == Role.WORKER && a.isEnabled() && a.getDeletedAt() == null)
                .orElseThrow(() -> ApiException.notFound("WORKER_NOT_FOUND", "작업자 정보를 찾을 수 없습니다."));
        WorkerProfile profile = workers.findById(id)
                .orElseThrow(() -> ApiException.notFound("WORKER_NOT_FOUND", "작업자 정보를 찾을 수 없습니다."));
        boolean changed = false;
        if (changes.containsKey("workerName")) {
            Object value = changes.get("workerName");
            if (!(value instanceof String name) || name.isBlank() || name.length() > 50) throw ApiException.badRequest("이름을 확인하세요.");
            String normalized = name.trim();
            changed |= !normalized.equals(profile.getWorkerName());
            profile.setWorkerName(normalized);
        }
        if (changes.containsKey("sex")) {
            Object value = changes.get("sex");
            if (!(value instanceof String sex) || !Set.of("M", "F", "U").contains(sex)) throw ApiException.badRequest("성별을 확인하세요.");
            changed |= !sex.equals(profile.getSex());
            profile.setSex(sex);
        }
        if (changes.containsKey("age")) {
            Object value = changes.get("age");
            if (!(value instanceof Integer age) || age < 0 || age > 150) throw ApiException.badRequest("나이를 확인하세요.");
            changed |= !age.equals(profile.getAge());
            profile.setAge(age);
        }
        account.setUpdatedAt(now());
        if (changed) eventPublisher.publishEvent(AdminDataChangedEvent.worker("worker-updated", id));
        return workerInfo(profile);
    }

    public void changePassword(long id, PasswordChange request) {
        validatePassword(request.newPassword());
            transactions.executeWithoutResult(status -> {
                Account account = accounts.findByIdForUpdate(id).filter(a -> a.getRole() == Role.WORKER && a.isEnabled() && a.getDeletedAt() == null).orElseThrow(ApiException::unauthorized);
                if (!matchesPassword(request.currentPassword(), account.getPasswordHash())) throw ApiException.unauthorized();
                boolean wasLocked = account.getLoginLockedAt() != null;
                account.setPasswordHash(encoder.encode(request.newPassword())); account.setUpdatedAt(now());
                account.setFailedLoginCount(0); account.setLoginLockedAt(null);
                tokens.revokeAll(id, now());
                if (wasLocked) eventPublisher.publishEvent(AdminDataChangedEvent.worker("worker-status-changed", id));
            });
    }

    public WorkerCreated resetPassword(long id) {
            return transactions.execute(status -> {
                Account account = accounts.findByIdForUpdate(id).filter(a -> a.getRole() == Role.WORKER && a.isEnabled() && a.getDeletedAt() == null).orElseThrow(() -> ApiException.notFound("WORKER_NOT_FOUND", "작업자 정보를 찾을 수 없습니다."));
                String password = "0000";
                boolean wasLocked = account.getLoginLockedAt() != null;
                account.setPasswordHash(encoder.encode(password)); account.setUpdatedAt(now());
                account.setFailedLoginCount(0); account.setLoginLockedAt(null);
                tokens.revokeAll(id, now());
                if (wasLocked) eventPublisher.publishEvent(AdminDataChangedEvent.worker("worker-status-changed", id));
                return new WorkerCreated(id, password);
            });
    }

    public void deleteAccount(long id, PasswordConfirmation request) {
            transactions.executeWithoutResult(status -> {
                Account account = accounts.findByIdForUpdate(id)
                        .filter(a -> a.getRole() == Role.WORKER && a.isEnabled() && a.getDeletedAt() == null)
                        .orElseThrow(ApiException::unauthorized);
                if (!matchesPassword(request.currentPassword(), account.getPasswordHash())) throw ApiException.unauthorized();
                WorkerProfile profile = workers.findById(id).orElseThrow(() -> ApiException.notFound("WORKER_NOT_FOUND", "작업자 정보를 찾을 수 없습니다."));
                deactivateWorker(profile);
            });
    }

    // Administrator deletion is repeatable. Keep the profile and event history in the database.
    public void deleteWorker(long id) {
        transactions.executeWithoutResult(status -> {
            Account account = accounts.findByIdForUpdate(id)
                    .filter(a -> a.getRole() == Role.WORKER)
                    .orElseThrow(() -> ApiException.notFound("WORKER_NOT_FOUND", "작업자 정보를 찾을 수 없습니다."));
            WorkerProfile profile = workers.findById(id)
                    .orElseThrow(() -> ApiException.notFound("WORKER_NOT_FOUND", "작업자 정보를 찾을 수 없습니다."));
            if (account.getDeletedAt() == null) deactivateWorker(profile);
        });
    }

    // Shared by worker withdrawal and administrator deletion to keep cleanup consistent.
    private void deactivateWorker(WorkerProfile profile) {
        Instant time = now();
        Account account = profile.getAccount();
        account.setEnabled(false);
        account.setDeletedAt(time);
        account.setUpdatedAt(time);
        account.setPasswordHash(encoder.encode(randomString(32)));
        jdbc.update("update worker_profiles set zone_id=null where worker_id=?", profile.getId());
        profile.setWorkerName("탈퇴한 작업자");
        profile.setSex(null);
        profile.setAge(null);
        tokens.revokeAll(profile.getId(), time);
        eventPublisher.publishEvent(AdminDataChangedEvent.worker("worker-deleted", profile.getId()));
    }

    /** Execution/device status only: this method never creates a safety event. */
    @Transactional
    public WorkerStatusResult reportWorkerStatus(long id, WorkerStatusReport request) {
        accounts.findByIdForUpdate(id).orElseThrow(ApiException::unauthorized);
        WorkerProfile profile = activeProfile(id);
        Instant receivedAt = now();
        Instant reportedAt = observationTime(request.reportedAt(), receivedAt);
        Instant watchAt = null;
        if (request.devices() != null && !request.devices().isEmpty()) {
            watchAt = observationTime(request.devices().get(0).lastSeenAt(), receivedAt);
            if (watchAt.isAfter(reportedAt.plusSeconds(60)))
                throw ApiException.badRequest("워치 관측 시각을 확인하세요.");
        }
        // Heart assessments are independent of transport/monitoring timestamps.
        if ((request.heartRateStatus() == null) != (request.measuredAt() == null))
            throw ApiException.badRequest("heartRateStatus와 measuredAt을 함께 보내세요.");
        Instant measuredAt = request.measuredAt() == null ? null : observationTime(request.measuredAt(), receivedAt);
        if (measuredAt != null) {
            if (measuredAt.isAfter(reportedAt.plusSeconds(60)))
                throw ApiException.badRequest("심박 측정 시각을 확인하세요.");
            Instant oldMeasurement = profile.getHeartRateMeasuredAt();
            if (oldMeasurement != null && measuredAt.isBefore(oldMeasurement))
                throw ApiException.conflict("HEART_RATE_OUT_OF_ORDER", "이전 심박 판정은 반영할 수 없습니다.");
            if (oldMeasurement != null && measuredAt.equals(oldMeasurement)
                    && request.heartRateStatus() != profile.getHeartRateStatus())
                throw ApiException.conflict("HEART_RATE_CONFLICT", "같은 측정 시각의 심박 상태가 다릅니다.");
        }
        Instant previous = profile.getStatusReportedAt();
        if (previous != null && reportedAt.isBefore(previous))
            throw ApiException.conflict("WORKER_STATUS_OUT_OF_ORDER", "이전 상태 보고는 반영할 수 없습니다.");
        if (previous != null && reportedAt.equals(previous)
                && request.monitoringStatus() != profile.getMonitoringStatus())
            throw ApiException.conflict("WORKER_STATUS_CONFLICT", "같은 시각에 다른 감시 상태가 보고되었습니다.");
        if (measuredAt != null) {
            profile.setHeartRateStatus(request.heartRateStatus());
            profile.setHeartRateMeasuredAt(measuredAt);
        }
        profile.setMonitoringStatus(request.monitoringStatus());
        profile.setStatusReportedAt(reportedAt);
        profile.setLastSeenAt(receivedAt);
        if (watchAt != null && (profile.getWatchLastSeenAt() == null || watchAt.isAfter(profile.getWatchLastSeenAt())))
            profile.setWatchLastSeenAt(watchAt);
        workers.saveAndFlush(profile);
        eventPublisher.publishEvent(AdminDataChangedEvent.worker("worker-status-changed", id));
        return new WorkerStatusResult(profile.getMonitoringStatus(), profile.getStatusReportedAt(),
                profile.getLastSeenAt(), profile.getWatchLastSeenAt(), profile.getHeartRateStatus(),
                profile.getHeartRateMeasuredAt(), HeartRateReportPolicy.freshness(profile.getHeartRateMeasuredAt(), receivedAt));
    }

    private Instant observationTime(Instant value, Instant receivedAt) {
        try {
            Instant normalized = Instant.ofEpochMilli(value.toEpochMilli());
            if (!normalized.isAfter(Instant.EPOCH) || normalized.isAfter(receivedAt.plusSeconds(60)))
                throw ApiException.badRequest("보고 시각을 확인하세요.");
            return normalized;
        } catch (ArithmeticException ex) {
            throw ApiException.badRequest("보고 시각을 확인하세요.");
        }
    }

    @Transactional
    public EventInfo createEvent(long id, NewEvent request) {
        // Preserve the app's existing event contract. Heart-rate risk arrives ONLY here.
        String sender = request.alertSender().trim();
        boolean heartRate = request.eventType() == EventType.ABNORMAL_VITAL
                && Set.of("ANDROID_HEART_RATE", "심박수 이상 SOS").contains(sender);
        accounts.findByIdForUpdate(id).orElseThrow(ApiException::unauthorized);
        WorkerProfile profile = activeProfile(id);
        Instant receivedAt = now();
        Instant occurredAt = heartRate ? observationTime(request.time(), receivedAt)
                : Instant.ofEpochMilli(request.time().toEpochMilli());
        profile.setLastSeenAt(receivedAt);
        if (heartRate) {
            var duplicates = events.findHeartRateRetries(id, EventType.ABNORMAL_VITAL, occurredAt,
                    Set.of("ANDROID_HEART_RATE", "심박수 이상 SOS"));
            if (!duplicates.isEmpty()) {
                eventPublisher.publishEvent(AdminDataChangedEvent.worker("worker-status-changed", id));
                return eventInfo(duplicates.get(0));
            }
        }
        SafetyEvent event = new SafetyEvent();
        event.setWorker(profile); event.setOccurredAt(occurredAt); event.setReceivedAt(receivedAt);
        event.setEventType(request.eventType()); event.setAlertSender(sender);
        SafetyEvent saved = events.saveAndFlush(event);
        eventPublisher.publishEvent(AdminDataChangedEvent.event("event-created", saved.getId(), id));
        eventPublisher.publishEvent(AdminDataChangedEvent.worker("worker-status-changed", id));
        return eventInfo(saved);
    }

    @Transactional(readOnly = true)
    public EventInfo event(long id) { return eventInfo(findEvent(id)); }

    @Transactional(readOnly = true)
    public PageResponse<EventInfo> events(Boolean processed, Long workerId, EventType type, int page, int size) {
        if (workerId != null && workerId <= 0) throw ApiException.badRequest("작업자 ID를 확인하세요.");
        Specification<SafetyEvent> spec = (root, query, cb) -> {
            var result = cb.conjunction();
            if (processed != null) result = cb.and(result, processed ? cb.isNotNull(root.get("processedAt")) : cb.isNull(root.get("processedAt")));
            if (workerId != null) result = cb.and(result, cb.equal(root.get("worker").get("id"), workerId));
            if (type != null) result = cb.and(result, cb.equal(root.get("eventType"), type));
            return result;
        };
        return response(events.findAll(spec, pageable(page, size, Sort.by(Sort.Order.desc("occurredAt"), Sort.Order.desc("id")))).map(this::eventInfo));
    }

    @Transactional(readOnly = true)
    public PageResponse<EventInfo> reports(String q, Long workerId, Instant from, Instant to, int page, int size) {
        if (from != null && to != null && from.isAfter(to)) throw ApiException.badRequest("조회 시작 시각은 종료 시각보다 앞서야 합니다.");
        if (workerId != null && workerId <= 0) throw ApiException.badRequest("작업자 ID를 확인하세요.");
        String term = q == null ? "" : q.trim().toLowerCase(java.util.Locale.ROOT);
        Specification<SafetyEvent> spec = (root, query, cb) -> {
            var result = cb.isNotNull(root.get("processedAt"));
            if (workerId != null) result = cb.and(result, cb.equal(root.get("worker").get("id"), workerId));
            if (from != null) result = cb.and(result, cb.greaterThanOrEqualTo(root.get("processedAt"), from));
            if (to != null) result = cb.and(result, cb.lessThan(root.get("processedAt"), to));
            if (!term.isEmpty()) {
                var worker = root.join("worker");
                var byWorker = cb.like(cb.lower(worker.get("workerName")), "%" + term + "%");
                var bySender = cb.like(cb.lower(root.get("alertSender")), "%" + term + "%");
                var byMemo = cb.like(cb.lower(root.get("adminMemo")), "%" + term + "%");
                var byWorkerId = cb.like(cb.function("str", String.class, worker.get("id")), "%" + term + "%");
                result = cb.and(result, cb.or(byWorker, bySender, byMemo, byWorkerId));
            }
            return result;
        };
        return response(events.findAll(spec, pageable(page, size, Sort.by(Sort.Order.desc("processedAt"), Sort.Order.desc("id")))).map(this::eventInfo));
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public void exportReports(String q, Long workerId, Instant from, Instant to, Writer writer) throws IOException {
        if (from != null && to != null && from.isAfter(to)) throw ApiException.badRequest("조회 시작 시각은 종료 시각보다 앞서야 합니다.");
        if (workerId != null && workerId <= 0) throw ApiException.badRequest("작업자 ID를 확인하세요.");
        writer.write('\uFEFF');
        writer.write("event_id,processed_at,worker_id,worker_name,event_type,sender,processed_by,admin_memo\r\n");
        String term = q == null ? "" : q.trim().toLowerCase(java.util.Locale.ROOT);
        Instant cursorTime = null;
        long cursorId = Long.MAX_VALUE;
        while (true) {
            StringBuilder sql = new StringBuilder("select e.event_id,e.processed_at,e.worker_id,w.worker_name,e.event_type,e.alert_sender,e.processed_by,e.admin_memo "
                    + "from safety_events e join worker_profiles w on w.worker_id=e.worker_id where e.processed_at is not null");
            java.util.List<Object> args = new java.util.ArrayList<>();
            if (workerId != null) { sql.append(" and e.worker_id=?"); args.add(workerId); }
            if (from != null) { sql.append(" and e.processed_at>=?"); args.add(from.toEpochMilli()); }
            if (to != null) { sql.append(" and e.processed_at<?"); args.add(to.toEpochMilli()); }
            if (!term.isEmpty()) {
                sql.append(" and (lower(w.worker_name) like ? or lower(e.alert_sender) like ? or lower(e.admin_memo) like ? or cast(e.worker_id as text) like ?)");
                String pattern = "%" + term + "%";
                args.add(pattern); args.add(pattern); args.add(pattern); args.add(pattern);
            }
            if (cursorTime != null) {
                sql.append(" and (e.processed_at<? or (e.processed_at=? and e.event_id<?))");
                args.add(cursorTime.toEpochMilli()); args.add(cursorTime.toEpochMilli()); args.add(cursorId);
            }
            sql.append(" order by e.processed_at desc,e.event_id desc limit 100");
            var rows = jdbc.query(sql.toString(), (rs, row) -> new ReportExportRow(rs.getLong("event_id"),
                    Instant.ofEpochMilli(rs.getLong("processed_at")), rs.getLong("worker_id"), rs.getString("worker_name"),
                    rs.getString("event_type"), rs.getString("alert_sender"),
                    rs.getObject("processed_by", Long.class), rs.getString("admin_memo")), args.toArray());
            if (rows.isEmpty()) break;
            for (ReportExportRow e : rows) writer.write(csv(e.eventId()) + "," + csv(e.processedAt()) + "," + csv(e.workerId()) + ","
                    + csv(e.workerName()) + "," + csv(e.eventType()) + "," + csv(e.alertSender()) + ","
                    + csv(e.processedBy()) + "," + csv(e.adminMemo()) + "\r\n");
            ReportExportRow last = rows.get(rows.size() - 1);
            cursorTime = last.processedAt();
            cursorId = last.eventId();
            if (rows.size() < 100) break;
        }
        writer.flush();
    }

    private record ReportExportRow(long eventId, Instant processedAt, long workerId, String workerName,
                                   String eventType, String alertSender, Long processedBy, String adminMemo) { }

    private static String csv(Object value) {
        String text = value == null ? "" : value.toString();
        if (text.matches("^[\\s\\u0000-\\u001f]*[=+\\-@].*")) text = "'" + text;
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    @Transactional
    public EventInfo processEvent(long id, String adminLogin, String memo) {
        Account admin = admin(adminLogin);
        String normalizedMemo = memo.trim();
        if (normalizedMemo.isEmpty() || normalizedMemo.length() > 500)
            throw ApiException.badRequest("처리 메모는 공백을 제외하고 1~500자여야 합니다.");
        SafetyEvent current = findEvent(id);
        if (events.process(id, admin, now(), normalizedMemo) == 0) {
            throw ApiException.conflict("EVENT_ALREADY_PROCESSED", "이미 처리된 이벤트입니다.");
        }
        eventPublisher.publishEvent(AdminDataChangedEvent.event("event-processed", id, current.getWorker().getId()));
        return eventInfo(findEvent(id));
    }

    @Transactional(readOnly = true)
    public Dashboard dashboard() {
        PageResponse<EventInfo> recent = events(null, null, null, 0, 10);
        return new Dashboard(accounts.countByRoleAndEnabledTrue(Role.WORKER), events.count(), events.countByProcessedAtIsNull(), recent.items());
    }

    @Transactional(readOnly = true)
    public Account admin(String loginId) {
        Account account = accounts.findByAdminLoginIdAndRole(loginId, Role.ADMIN).orElseThrow(ApiException::unauthorized);
        if (!account.isEnabled() || account.getDeletedAt() != null) throw ApiException.unauthorized();
        return account;
    }

    @Transactional(readOnly = true)
    public Account adminForLogin(String loginId) {
        Account account = accounts.findByAdminLoginId(loginId).filter(a -> a.getRole() == Role.ADMIN || a.getRole() == Role.VIEWER)
                .orElseThrow(ApiException::unauthorized);
        if (!account.isEnabled() || account.getDeletedAt() != null) throw ApiException.unauthorized();
        return account;
    }

    @Transactional
    public void changeAdminPassword(String loginId, PasswordChange request) {
        Account account = accounts.findByAdminLoginId(loginId).filter(a -> a.getRole() == Role.ADMIN || a.getRole() == Role.VIEWER)
                .orElseThrow(ApiException::unauthorized);
        if (!account.isEnabled() || account.getDeletedAt() != null) throw ApiException.unauthorized();
        if (!matchesPassword(request.currentPassword(), account.getPasswordHash()))
            throw ApiException.unauthorized();
        validatePassword(request.newPassword());
        if (matchesPassword(request.newPassword(), account.getPasswordHash()))
            throw ApiException.badRequest("새 비밀번호는 현재 비밀번호와 달라야 합니다.");
        account.setPasswordHash(encoder.encode(request.newPassword()));
        account.setMustChangePassword(false);
        account.setUpdatedAt(now());
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCommit() {
                        closeAdminStreams(loginId);
                        adminSessionRegistry.expireNow(loginId);
                    }
                });
    }

    private void closeAdminStreams(String loginId) {
        if (adminEventStreamHub != null) adminEventStreamHub.closePrincipal(loginId);
    }

    private WorkerProfile profile(long id) {
        if (id <= 0) throw ApiException.badRequest("작업자 ID를 확인하세요.");
        return workers.findById(id).filter(p -> p.getAccount().getRole() == Role.WORKER)
                .orElseThrow(() -> ApiException.notFound("WORKER_NOT_FOUND", "작업자 정보를 찾을 수 없습니다."));
    }
    private WorkerProfile activeProfile(long id) {
        WorkerProfile profile = profile(id);
        if (!profile.getAccount().isEnabled() || profile.getAccount().getDeletedAt() != null) throw ApiException.notFound("WORKER_NOT_FOUND", "작업자 정보를 찾을 수 없습니다.");
        return profile;
    }
    private SafetyEvent findEvent(long id) {
        if (id <= 0) throw ApiException.badRequest("이벤트 ID를 확인하세요.");
        return events.findById(id).orElseThrow(() -> ApiException.notFound("EVENT_NOT_FOUND", "이벤트를 찾을 수 없습니다."));
    }
    private WorkerInfo workerInfo(WorkerProfile p) { return new WorkerInfo(p.getId(), p.getWorkerName(), p.getSex(), p.getAge(), p.getAccount().isEnabled(), p.getAccount().getLoginLockedAt() != null, p.getAccount().getDeletedAt() != null, p.getMonitoringStatus(), p.getStatusReportedAt(), p.getLastSeenAt(), p.getWatchLastSeenAt(), p.getHeartRateStatus(), p.getHeartRateMeasuredAt(), HeartRateReportPolicy.freshness(p.getHeartRateMeasuredAt(), now())); }
    private EventInfo eventInfo(SafetyEvent e) { return new EventInfo(e.getId(), e.getWorker().getId(), e.getWorker().getWorkerName(), e.getOccurredAt(), e.getReceivedAt(), e.getEventType(), e.getAlertSender(), e.getProcessedAt(), e.getProcessedBy() == null ? null : e.getProcessedBy().getId(), e.getAdminMemo()); }
    private Pageable pageable(int page, int size, Sort sort) {
        if (page < 0 || size < 1 || size > 100) throw ApiException.badRequest("페이지 값을 확인하세요.");
        return PageRequest.of(page, size, sort);
    }
    private static <T> PageResponse<T> response(Page<T> p) { return new PageResponse<>(p.getContent(), p.getNumber(), p.getSize(), p.getTotalElements(), p.getTotalPages()); }
    private Instant now() { return Instant.ofEpochMilli(clock.instant().toEpochMilli()); }

    public record AdminSummary(long adminId, String loginId, String role, boolean active, Instant createdAt) { }
    public record AdminCreated(long adminId, String loginId, String temporaryPassword) { }

    @Transactional(readOnly = true)
    public OperationsSettings operationsSettings() {
        Integer stale = jdbc.query("select setting_value from app_settings where setting_key='staleMinutes'",
                rs -> rs.next() ? Integer.valueOf(rs.getString(1)) : 15);
        Integer offline = jdbc.query("select setting_value from app_settings where setting_key='offlineMinutes'",
                rs -> rs.next() ? Integer.valueOf(rs.getString(1)) : 60);
        String severity = jdbc.query("select setting_value from app_settings where setting_key='alertSeverity'",
                rs -> rs.next() ? rs.getString(1) : "HIGH");
        return new OperationsSettings(stale, offline, severity);
    }

    @Transactional
    public OperationsSettings updateOperationsSettings(OperationsSettings settings) {
        if (settings.staleMinutes() >= settings.offlineMinutes())
            throw ApiException.badRequest("지연 기준은 오프라인 기준보다 짧아야 합니다.");
        for (var entry : Map.of("staleMinutes", Integer.toString(settings.staleMinutes()),
                "offlineMinutes", Integer.toString(settings.offlineMinutes()), "alertSeverity", settings.alertSeverity()).entrySet())
            jdbc.update("insert into app_settings(setting_key, setting_value, updated_at) values (?, ?, ?) "
                    + "on conflict(setting_key) do update set setting_value=excluded.setting_value, updated_at=excluded.updated_at",
                    entry.getKey(), entry.getValue(), now().toEpochMilli());
        return settings;
    }

    public record OperationsSettings(int staleMinutes, int offlineMinutes, String alertSeverity) { }

    @Transactional(readOnly = true)
    public java.util.List<ZoneSummary> zones() {
        return jdbc.query("select z.zone_id,z.name,count(a.account_id) from work_zones z "
                + "left join worker_profiles w on w.zone_id=z.zone_id left join accounts a on a.account_id=w.worker_id "
                + "and a.role='WORKER' and a.enabled and a.deleted_at is null group by z.zone_id,z.name order by z.name",
                (rs, row) -> new ZoneSummary(rs.getLong(1), rs.getString(2), rs.getInt(3)));
    }
    private void lockZoneWrites() {
        jdbc.execute("lock table work_zones in share row exclusive mode");
    }
    @Transactional
    public ZoneSummary createZone(String name) {
        lockZoneWrites();
        String normalized=name.trim(); if(normalized.isEmpty()||normalized.length()>100)throw ApiException.badRequest("구역 이름을 확인하세요.");
        if (jdbc.queryForObject("select count(*) from work_zones where name=?", Integer.class, normalized) > 0)
            throw ApiException.conflict("ZONE_NAME_EXISTS", "이미 사용 중인 구역 이름입니다.");
        long id;
        try { id=jdbc.queryForObject("insert into work_zones(name) values (?) returning zone_id",Long.class,normalized); }
        catch (DataIntegrityViolationException ex) { throw ApiException.conflict("ZONE_NAME_EXISTS", "이미 사용 중인 구역 이름입니다."); }
        return new ZoneSummary(id,normalized,0);
    }
    @Transactional(readOnly = true)
    public ZoneSummary zone(long id) {
        return jdbc.query("select z.zone_id,z.name,count(a.account_id) from work_zones z left join worker_profiles w on w.zone_id=z.zone_id "
                        + "left join accounts a on a.account_id=w.worker_id and a.role='WORKER' and a.enabled and a.deleted_at is null "
                        + "where z.zone_id=? group by z.zone_id,z.name",
                rs->rs.next()?new ZoneSummary(rs.getLong(1),rs.getString(2),rs.getInt(3)):null,id);
    }
    @Transactional
    public ZoneSummary updateZone(long id,String name) {
        lockZoneWrites();
        String normalized=name.trim();if(normalized.isEmpty()||normalized.length()>100)throw ApiException.badRequest("구역 이름을 확인하세요.");
        if (jdbc.queryForObject("select count(*) from work_zones where name=? and zone_id<>?", Integer.class, normalized, id) > 0)
            throw ApiException.conflict("ZONE_NAME_EXISTS", "이미 사용 중인 구역 이름입니다.");
        int changed;
        try { changed=jdbc.update("update work_zones set name=? where zone_id=?",normalized,id); }
        catch (DataIntegrityViolationException ex) { throw ApiException.conflict("ZONE_NAME_EXISTS", "이미 사용 중인 구역 이름입니다."); }
        if(changed==0)throw ApiException.notFound("ZONE_NOT_FOUND","구역을 찾을 수 없습니다.");return zone(id);
    }
    @Transactional
    public void deleteZone(long id) {
        lockZoneWrites();
        if(jdbc.queryForObject("select count(*) from worker_profiles where zone_id=?",Integer.class,id)>0)
            throw ApiException.conflict("ZONE_HAS_WORKERS","배정된 작업자를 먼저 해제하세요.");
        if(jdbc.update("delete from work_zones where zone_id=?",id)==0)throw ApiException.notFound("ZONE_NOT_FOUND","구역을 찾을 수 없습니다.");
    }
    @Transactional
    public void assignWorkerZone(long workerId,Long zoneId) {
        lockZoneWrites();
        Account account = accounts.findByIdForUpdate(workerId).filter(a -> a.getRole() == Role.WORKER)
                .orElseThrow(() -> ApiException.notFound("WORKER_NOT_FOUND", "작업자를 찾을 수 없습니다."));
        if (zoneId != null && (!account.isEnabled() || account.getDeletedAt() != null))
            throw ApiException.notFound("WORKER_NOT_FOUND", "활성 작업자를 찾을 수 없습니다.");
        if(zoneId!=null&&jdbc.queryForObject("select count(*) from work_zones where zone_id=?",Integer.class,zoneId)==0)
            throw ApiException.notFound("ZONE_NOT_FOUND","구역을 찾을 수 없습니다.");
        if(jdbc.update("update worker_profiles set zone_id=? where worker_id=?",zoneId,workerId)==0)
            throw ApiException.notFound("WORKER_NOT_FOUND","활성 작업자를 찾을 수 없습니다.");
        eventPublisher.publishEvent(AdminDataChangedEvent.worker("worker-updated",workerId));
    }
    public record ZoneSummary(long zoneId,String name,int workerCount) { }

    @Transactional(readOnly = true)
    public WorkerStatusSummary workerStatusSummary() {
        var settings = operationsSettings();
        Instant instant = now();
        int online = 0, stale = 0, offline = 0, notReceived = 0, heartDanger = 0, heartUnknown = 0;
        int critical = 0, high = 0, medium = 0;
        for (WorkerProfile p : workers.findAll()) {
            if (!p.getAccount().isEnabled() || p.getAccount().getDeletedAt() != null) continue;
            Instant seen = p.getLastSeenAt();
            long age = seen == null ? Long.MAX_VALUE : Duration.between(seen, instant).toMinutes();
            String connection;
            if (seen == null) { notReceived++; connection = "NOT_RECEIVED"; }
            else if (age >= settings.offlineMinutes()) { offline++; connection = "OFFLINE"; }
            else if (age >= settings.staleMinutes()) { stale++; connection = "STALE"; }
            else { online++; connection = "ONLINE"; }
            String freshness = HeartRateReportPolicy.freshness(p.getHeartRateMeasuredAt(), instant);
            if (p.getHeartRateStatus() == HeartRateStatus.DANGER && "FRESH".equals(freshness)) heartDanger++;
            else if (p.getHeartRateStatus() == null || !"FRESH".equals(freshness)) heartUnknown++;
            switch (responsePriority(p,connection,freshness)) {
                case "CRITICAL" -> critical++;
                case "HIGH" -> high++;
                case "MEDIUM" -> medium++;
            }
        }
        return new WorkerStatusSummary(online, stale, offline, notReceived, heartDanger, heartUnknown, critical, high, medium);
    }
    public record WorkerStatusSummary(int online, int stale, int offline, int notReceived, int heartDanger, int heartUnknown, int critical, int high, int medium) { }

    @Transactional
    public WeatherNoticeSummary sendWeatherNotice(String loginId, String message) {
        String normalized = message == null ? "" : message.trim();
        if (normalized.isEmpty() || normalized.length() > 500) throw ApiException.badRequest("주의 메시지는 1~500자로 입력하세요.");
        Account sender = adminForLogin(loginId);
        long noticeId = jdbc.queryForObject("insert into weather_notices(sender_account_id,message,created_at) values (?,?,?) returning notice_id",
                Long.class, sender.getId(), normalized, now().toEpochMilli());
        jdbc.update("insert into weather_notice_recipients(notice_id,account_id) select ?,account_id from accounts "
                        + "where role in ('ADMIN','VIEWER') and enabled and deleted_at is null", noticeId);
        eventPublisher.publishEvent(AdminDataChangedEvent.event("weather-notices-updated", noticeId, 0));
        return weatherNotice(loginId, noticeId);
    }

    @Transactional(readOnly = true)
    public java.util.List<WeatherNoticeSummary> weatherNotices(String loginId) {
        return weatherNotices(loginId, null, 50);
    }

    @Transactional(readOnly = true)
    public java.util.List<WeatherNoticeSummary> weatherNotices(String loginId, Long beforeNoticeId, int size) {
        if (size < 1 || size > 100 || (beforeNoticeId != null && beforeNoticeId <= 0))
            throw ApiException.badRequest("메시지 조회 조건을 확인하세요.");
        Account recipient = adminForLogin(loginId);
        String sql = "select n.notice_id,n.message,n.sender_account_id,a.admin_login_id,n.created_at,r.read_at "
                + "from weather_notice_recipients r join weather_notices n on n.notice_id=r.notice_id "
                + "join accounts a on a.account_id=n.sender_account_id where r.account_id=?";
        java.util.List<Object> args = new java.util.ArrayList<>();
        args.add(recipient.getId());
        if (beforeNoticeId != null) { sql += " and n.notice_id < ?"; args.add(beforeNoticeId); }
        sql += " order by n.created_at desc,n.notice_id desc limit ?";
        args.add(size);
        return jdbc.query(sql,
                (rs, row) -> new WeatherNoticeSummary(rs.getLong(1),rs.getString(2),rs.getLong(3),rs.getString(4),
                        Instant.ofEpochMilli(rs.getLong(5)),rs.getObject(6)==null?null:Instant.ofEpochMilli(rs.getLong(6))),
                args.toArray());
    }

    @Transactional(readOnly = true)
    public int unreadWeatherNoticeCount(String loginId) {
        Account recipient = adminForLogin(loginId);
        return jdbc.queryForObject("select count(*) from weather_notice_recipients where account_id=? and read_at is null", Integer.class, recipient.getId());
    }

    @Transactional
    public WeatherNoticeSummary markWeatherNoticeRead(String loginId, long noticeId) {
        Account recipient = adminForLogin(loginId);
        jdbc.update("update weather_notice_recipients set read_at=coalesce(read_at,?) where notice_id=? and account_id=?",
                now().toEpochMilli(), noticeId, recipient.getId());
        WeatherNoticeSummary summary = weatherNotice(loginId, noticeId);
        if (summary == null) throw ApiException.notFound("WEATHER_NOTICE_NOT_FOUND","주의 메시지를 찾을 수 없습니다.");
        eventPublisher.publishEvent(AdminDataChangedEvent.event("weather-notices-updated", noticeId, 0));
        return summary;
    }

    private WeatherNoticeSummary weatherNotice(String loginId, long noticeId) {
        Account recipient = adminForLogin(loginId);
        return jdbc.query("select n.notice_id,n.message,n.sender_account_id,a.admin_login_id,n.created_at,r.read_at "
                        + "from weather_notice_recipients r join weather_notices n on n.notice_id=r.notice_id "
                        + "join accounts a on a.account_id=n.sender_account_id where r.account_id=? and n.notice_id=?",
                rs -> rs.next()?new WeatherNoticeSummary(rs.getLong(1),rs.getString(2),rs.getLong(3),rs.getString(4),
                        Instant.ofEpochMilli(rs.getLong(5)),rs.getObject(6)==null?null:Instant.ofEpochMilli(rs.getLong(6))):null,
                recipient.getId(),noticeId);
    }
    public record WeatherNoticeSummary(long noticeId,String message,long senderId,String senderLoginId,Instant createdAt,Instant readAt) { }

    @Transactional(readOnly = true)
    public PageResponse<AdminWorkerInfo> adminWorkers(int page,int size) {
        var workersPage=workers.findAll(pageable(page,size,Sort.by("id")));
        var settings=operationsSettings(); Instant instant=now();
        return response(workersPage.map(p->{
            Instant seen=p.getLastSeenAt(); long age=seen==null?Long.MAX_VALUE:Duration.between(seen,instant).toMinutes();
            String connection=seen==null?"NOT_RECEIVED":age>=settings.offlineMinutes()?"OFFLINE":age>=settings.staleMinutes()?"STALE":"ONLINE";
            String freshness=HeartRateReportPolicy.freshness(p.getHeartRateMeasuredAt(),instant);
            Long zoneId=jdbc.query("select zone_id from worker_profiles where worker_id=?",rs->rs.next()?(Long)rs.getObject(1):null,p.getId());
            String zone=zoneId==null?null:jdbc.query("select name from work_zones where zone_id=?",rs->rs.next()?rs.getString(1):null,zoneId);
            String priority=responsePriority(p,connection,freshness);
            return new AdminWorkerInfo(p.getId(),p.getWorkerName(),p.getSex(),p.getAge(),p.getAccount().isEnabled(),
                    p.getAccount().getLoginLockedAt()!=null,p.getAccount().getDeletedAt()!=null,p.getMonitoringStatus(),
                    p.getStatusReportedAt(),seen,p.getWatchLastSeenAt(),p.getHeartRateStatus(),p.getHeartRateMeasuredAt(),
                    freshness,connection,zone,zoneId,priority);
        }));
    }

    @Transactional(readOnly = true)
    public AdminWorkerInfo adminWorker(long workerId) {
        var page = workers.findById(workerId);
        if (page.isEmpty() || page.get().getAccount().getRole() != Role.WORKER)
            throw ApiException.notFound("WORKER_NOT_FOUND", "작업자 정보를 찾을 수 없습니다.");
        var p = page.get();
        var settings = operationsSettings();
        Instant instant = now();
        Instant seen = p.getLastSeenAt();
        long age = seen == null ? Long.MAX_VALUE : Duration.between(seen, instant).toMinutes();
        String connection = seen == null ? "NOT_RECEIVED" : age >= settings.offlineMinutes() ? "OFFLINE" : age >= settings.staleMinutes() ? "STALE" : "ONLINE";
        String freshness = HeartRateReportPolicy.freshness(p.getHeartRateMeasuredAt(), instant);
        Long zoneId = jdbc.query("select zone_id from worker_profiles where worker_id=?", rs -> rs.next() ? (Long) rs.getObject(1) : null, workerId);
        String zone = zoneId == null ? null : jdbc.query("select name from work_zones where zone_id=?", rs -> rs.next() ? rs.getString(1) : null, zoneId);
        String priority = responsePriority(p,connection,freshness);
        return new AdminWorkerInfo(p.getId(), p.getWorkerName(), p.getSex(), p.getAge(), p.getAccount().isEnabled(),
                p.getAccount().getLoginLockedAt() != null, p.getAccount().getDeletedAt() != null, p.getMonitoringStatus(),
                p.getStatusReportedAt(), seen, p.getWatchLastSeenAt(), p.getHeartRateStatus(), p.getHeartRateMeasuredAt(),
                freshness, connection, zone, zoneId, priority);
    }

    private String responsePriority(WorkerProfile worker, String connection, String freshness) {
        boolean danger = worker.getHeartRateStatus() == HeartRateStatus.DANGER && "FRESH".equals(freshness);
        var counts = jdbc.queryForObject("select count(*) filter(where event_type='FALL_DETECTED' or "
                        + "(event_type='ABNORMAL_VITAL' and alert_sender in ('ANDROID_HEART_RATE','심박수 이상 SOS'))), "
                        + "count(*) filter(where event_type <> 'ABNORMAL_VITAL' or alert_sender <> '심박수 이상 SOS · 테스트') "
                        + "from safety_events where worker_id=? and processed_at is null",
                (rs, row) -> new long[]{rs.getLong(1),rs.getLong(2)}, worker.getId());
        if (danger || counts[0] > 0) return "CRITICAL";
        if (counts[1] > 0 || "OFFLINE".equals(connection)) return "HIGH";
        if (!"ONLINE".equals(connection) || !"FRESH".equals(freshness)) return "MEDIUM";
        return "LOW";
    }
    private String randomString(int bytes) { byte[] value = new byte[bytes]; random.nextBytes(value); return Base64.getUrlEncoder().withoutPadding().encodeToString(value); }
    public static String hash(String raw) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static void validatePassword(String password) {
        if (password == null || password.length() < 12 || password.length() > 64 || password.getBytes(StandardCharsets.UTF_8).length > 72)
            throw ApiException.badRequest("비밀번호는 12~64자 및 UTF-8 72바이트 이하여야 합니다.");
    }
    private boolean matchesPassword(String password, String hash) {
        return password != null && password.getBytes(StandardCharsets.UTF_8).length <= 72 && encoder.matches(password, hash);
    }
}
