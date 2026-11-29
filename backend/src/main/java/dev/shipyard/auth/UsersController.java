package dev.shipyard.auth;

import dev.shipyard.audit.AuditActions;
import dev.shipyard.audit.AuditService;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** User management for administrators (Settings > Users). */
@RestController
@RequestMapping("/api/users")
public class UsersController {
    public record UserView(String id, String username, String role, String createdAt, String lastLoginAt) {
        static UserView of(User u) {
            return new UserView(u.id(), u.username(), u.role(), u.createdAt(), u.lastLoginAt());
        }
    }

    public record NewUser(String username, String password, String role) {}

    public record RoleChange(String role) {}

    public record PasswordReset(String password) {}

    private final UserService users;
    private final AuditService audit;

    public UsersController(UserService users, AuditService audit) {
        this.users = users;
        this.audit = audit;
    }

    @GetMapping
    List<UserView> list() {
        return users.list().stream().map(UserView::of).toList();
    }

    @PostMapping
    UserView create(@RequestBody NewUser body) {
        User u = users.create(body.username(), body.password(), body.role());
        audit.record(AuditActions.USER_CREATED, "USER", u.id(), Map.of("username", u.username(), "role", u.role()));
        return UserView.of(u);
    }

    @PatchMapping("/{id}")
    UserView changeRole(@PathVariable String id, @RequestBody RoleChange body, Principal principal) {
        User u = users.changeRole(id, body.role(), principal.getName());
        audit.record(AuditActions.USER_UPDATED, "USER", u.id(), Map.of("username", u.username(), "role", u.role()));
        return UserView.of(u);
    }

    @PostMapping("/{id}/password")
    ResponseEntity<Void> resetPassword(@PathVariable String id, @RequestBody PasswordReset body, Principal principal) {
        users.resetPassword(id, body.password(), principal.getName());
        audit.record(AuditActions.USER_UPDATED, "USER", id, Map.of("action", "password reset"));
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> delete(@PathVariable String id, Principal principal) {
        User u = users.delete(id, principal.getName());
        audit.record(AuditActions.USER_DELETED, "USER", u.id(), Map.of("username", u.username()));
        return ResponseEntity.noContent().build();
    }
}
