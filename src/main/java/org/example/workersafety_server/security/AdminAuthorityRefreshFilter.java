package org.example.workersafety_server.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.example.workersafety_server.exception.ApiException;
import org.example.workersafety_server.service.SafetyService;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

public class AdminAuthorityRefreshFilter extends OncePerRequestFilter {
    private final SafetyService service;

    public AdminAuthorityRefreshFilter(SafetyService service) { this.service = service; }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !path.startsWith("/admin/") && !path.startsWith("/api/admin/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.isAuthenticated() && !(authentication instanceof AnonymousAuthenticationToken)) {
            try {
                var account = service.adminForLogin(authentication.getName());
                boolean passwordRoute = path.equals("/admin/password-required") || path.equals("/admin/logout")
                        || path.equals("/api/admin/me/password") || path.startsWith("/css/") || path.startsWith("/js/");
                if (account.isMustChangePassword() && !passwordRoute) {
                    if (path.startsWith("/api/")) response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    else response.sendRedirect(request.getContextPath() + "/admin/password-required");
                    return;
                }
                var updated = UsernamePasswordAuthenticationToken.authenticated(authentication.getPrincipal(),
                        authentication.getCredentials(), List.of(new SimpleGrantedAuthority("ROLE_" + account.getRole().name())));
                updated.setDetails(authentication.getDetails());
                SecurityContextHolder.getContext().setAuthentication(updated);
            } catch (ApiException invalidAccount) {
                SecurityContextHolder.clearContext();
                var session = request.getSession(false);
                if (session != null) session.invalidate();
            }
        }
        chain.doFilter(request, response);
    }
}
