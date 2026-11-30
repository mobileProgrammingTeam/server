package org.example.workersafety_server.service;

import jakarta.servlet.http.HttpSession;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;

@Component
public class AdminSessionRegistry {
    private final ConcurrentHashMap<String, HttpSession> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> principals = new ConcurrentHashMap<>();

    public void register(HttpSession session, String principal) {
        if (session != null) {
            sessions.put(session.getId(), session);
            principals.put(session.getId(), principal);
        }
    }

    public void expireNow(String loginId) {
        sessions.forEach((id, session) -> {
            if (loginId.equals(principals.get(id))) {
                sessions.remove(id, session);
                principals.remove(id);
                try { session.invalidate(); } catch (IllegalStateException ignored) { }
            }
        });
    }
}
