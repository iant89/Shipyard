package dev.shipyard.auth;

import dev.shipyard.common.BadRequestException;
import dev.shipyard.common.ConflictException;
import dev.shipyard.common.Ids;
import dev.shipyard.common.NotFoundException;
import dev.shipyard.common.Time;
import dev.shipyard.config.PlatformProperties;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
public class UserService implements UserDetailsService {
    private static final Logger log = LoggerFactory.getLogger(UserService.class);

    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final PlatformProperties props;

    public UserService(UserRepository users, PasswordEncoder encoder, PlatformProperties props) {
        this.users = users;
        this.encoder = encoder;
        this.props = props;
    }

    @Override
    public UserDetails loadUserByUsername(String username) {
        User u = users.findByUsername(username).orElseThrow(() -> new UsernameNotFoundException(username));
        return new org.springframework.security.core.userdetails.User(u.username(), u.passwordHash(),
                List.of(new SimpleGrantedAuthority("ROLE_" + u.role())));
    }

    public boolean setupRequired() {
        return users.count() == 0;
    }

    /** Creates the first administrator. Only allowed while no users exist. */
    public synchronized User createInitialAdmin(String username, String password) {
        if (!setupRequired()) throw new ConflictException("Platform is already set up");
        validate(username, password);
        User u = new User(Ids.uuid(), username.strip(), encoder.encode(password), User.ADMINISTRATOR, Time.now(), null);
        users.insert(u);
        return u;
    }

    public void changePassword(String username, String current, String next) {
        User u = users.findByUsername(username).orElseThrow();
        if (!encoder.matches(current, u.passwordHash())) throw new BadRequestException("Current password is incorrect");
        validate(username, next);
        users.updatePassword(u.id(), encoder.encode(next));
    }

    public List<User> list() {
        return users.findAll();
    }

    public Optional<User> findByUsername(String username) {
        return users.findByUsername(username);
    }

    public void recordLogin(String username) {
        users.touchLogin(username, Time.now());
    }

    /** Adds a user; the administrator chooses the first password and shares it. */
    public synchronized User create(String username, String password, String role) {
        validate(username, password);
        String r = role(role);
        if (users.findByUsername(username.strip()).isPresent()) throw new ConflictException("A user named " + username.strip() + " already exists");
        User u = new User(Ids.uuid(), username.strip(), encoder.encode(password), r, Time.now(), null);
        users.insert(u);
        return users.findById(u.id()).orElseThrow();
    }

    /** Changes another user's role. The platform always keeps at least one administrator. */
    public synchronized User changeRole(String id, String role, String actor) {
        User u = get(id);
        String r = role(role);
        if (u.username().equals(actor)) throw new BadRequestException("You cannot change your own role");
        if (User.ADMINISTRATOR.equals(u.role()) && !User.ADMINISTRATOR.equals(r) && users.countByRole(User.ADMINISTRATOR) <= 1) {
            throw new ConflictException("Shipyard needs at least one administrator");
        }
        users.updateRole(u.id(), r);
        return get(id);
    }

    /** Sets a new password for another user, e.g. one who forgot theirs. */
    public void resetPassword(String id, String password, String actor) {
        User u = get(id);
        if (u.username().equals(actor)) throw new BadRequestException("Change your own password under Account, with your current password");
        validate(u.username(), password);
        users.updatePassword(u.id(), encoder.encode(password));
    }

    /** Removes a user; their sessions end on their next request. */
    public synchronized User delete(String id, String actor) {
        User u = get(id);
        if (u.username().equals(actor)) throw new BadRequestException("You cannot remove yourself");
        if (User.ADMINISTRATOR.equals(u.role()) && users.countByRole(User.ADMINISTRATOR) <= 1) {
            throw new ConflictException("Shipyard needs at least one administrator");
        }
        users.delete(u.id());
        return u;
    }

    private User get(String id) {
        return users.findById(id).orElseThrow(() -> new NotFoundException("User not found"));
    }

    private static String role(String role) {
        String r = role == null ? "" : role.strip().toUpperCase(java.util.Locale.ROOT);
        if (!User.isRole(r)) throw new BadRequestException("Role must be ADMINISTRATOR or DEVELOPER");
        return r;
    }

    @EventListener(ApplicationReadyEvent.class)
    void bootstrapAdmin() {
        if (setupRequired() && props.initialAdminUsername() != null && props.initialAdminPassword() != null
                && !props.initialAdminPassword().isBlank()) {
            createInitialAdmin(props.initialAdminUsername(), props.initialAdminPassword());
            log.info("Created initial administrator '{}' from configuration", props.initialAdminUsername());
        }
    }

    private static void validate(String username, String password) {
        if (username == null || !username.strip().matches("[A-Za-z0-9._-]{3,64}")) {
            throw new BadRequestException("Username must be 3-64 characters: letters, digits, '.', '_' or '-'");
        }
        if (password == null || password.length() < 10) {
            throw new BadRequestException("Password must be at least 10 characters");
        }
    }
}
