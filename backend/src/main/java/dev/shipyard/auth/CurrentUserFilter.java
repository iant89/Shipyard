package dev.shipyard.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Applies user changes to existing sessions on their next request: a removed
 * user is signed out, and a changed role takes effect without signing in
 * again. Sessions otherwise keep the authorities from when they signed in.
 */
final class CurrentUserFilter extends OncePerRequestFilter {
    private final UserRepository users;

    CurrentUserFilter(UserRepository users) {
        this.users = users;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
            chain.doFilter(req, res);
            return;
        }
        Optional<User> user = users.findByUsername(auth.getName());
        if (user.isEmpty()) {
            SecurityContextHolder.clearContext();
            HttpSession session = req.getSession(false);
            if (session != null) session.invalidate();
            if (req.getRequestURI().startsWith("/api/")) {
                res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                res.setContentType("application/json");
                res.getWriter().write("{\"status\":401,\"detail\":\"Your account was removed\"}");
                return;
            }
            chain.doFilter(req, res);
            return;
        }
        List<GrantedAuthority> authorities = List.of(new SimpleGrantedAuthority("ROLE_" + user.get().role()));
        if (!authorities.equals(List.copyOf(auth.getAuthorities()))) {
            var updated = UsernamePasswordAuthenticationToken.authenticated(auth.getPrincipal(), null, authorities);
            updated.setDetails(auth.getDetails());
            var ctx = SecurityContextHolder.createEmptyContext();
            ctx.setAuthentication(updated);
            SecurityContextHolder.setContext(ctx);
        }
        chain.doFilter(req, res);
    }
}
