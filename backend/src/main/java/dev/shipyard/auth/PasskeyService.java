package dev.shipyard.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yubico.webauthn.AssertionRequest;
import com.yubico.webauthn.AssertionResult;
import com.yubico.webauthn.CredentialRepository;
import com.yubico.webauthn.FinishAssertionOptions;
import com.yubico.webauthn.FinishRegistrationOptions;
import com.yubico.webauthn.RegisteredCredential;
import com.yubico.webauthn.RelyingParty;
import com.yubico.webauthn.RegistrationResult;
import com.yubico.webauthn.StartAssertionOptions;
import com.yubico.webauthn.StartRegistrationOptions;
import com.yubico.webauthn.data.AuthenticatorAssertionResponse;
import com.yubico.webauthn.data.AuthenticatorAttestationResponse;
import com.yubico.webauthn.data.AuthenticatorSelectionCriteria;
import com.yubico.webauthn.data.ByteArray;
import com.yubico.webauthn.data.ClientAssertionExtensionOutputs;
import com.yubico.webauthn.data.ClientRegistrationExtensionOutputs;
import com.yubico.webauthn.data.PublicKeyCredential;
import com.yubico.webauthn.data.PublicKeyCredentialCreationOptions;
import com.yubico.webauthn.data.PublicKeyCredentialDescriptor;
import com.yubico.webauthn.data.RelyingPartyIdentity;
import com.yubico.webauthn.data.ResidentKeyRequirement;
import com.yubico.webauthn.data.UserIdentity;
import com.yubico.webauthn.data.UserVerificationRequirement;
import com.yubico.webauthn.data.exception.Base64UrlException;
import com.yubico.webauthn.exception.AssertionFailedException;
import com.yubico.webauthn.exception.RegistrationFailedException;
import dev.shipyard.common.BadRequestException;
import dev.shipyard.common.ConflictException;
import dev.shipyard.common.Ids;
import dev.shipyard.common.NotFoundException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

/** WebAuthn ceremonies and credential storage for optional, discoverable passkeys. */
@Service
public class PasskeyService implements CredentialRepository {
    private static final long CHALLENGE_LIFETIME_MILLIS = Duration.ofMinutes(5).toMillis();
    private static final String REGISTRATION = "REGISTRATION";
    private static final String ASSERTION = "ASSERTION";

    private static final RowMapper<CredentialRow> CREDENTIAL_MAPPER = (rs, row) -> new CredentialRow(
            rs.getString("credential_id"), rs.getString("user_handle"), rs.getString("public_key_cose"),
            rs.getLong("signature_count"));

    private final JdbcTemplate jdbc;
    private final UserRepository users;
    private final ObjectMapper mapper;
    private final boolean enabled;
    private final RelyingParty relyingParty;

    public PasskeyService(
            JdbcTemplate jdbc,
            UserRepository users,
            ObjectMapper mapper,
            @Value("${shipyard.passkeys.rp-id:}") String configuredRpId,
            @Value("${shipyard.passkeys.origins:}") String configuredOrigins) {
        this.jdbc = jdbc;
        this.users = users;
        this.mapper = mapper;

        String rpId = configuredRpId == null ? "" : configuredRpId.strip().toLowerCase(Locale.ROOT);
        Set<String> origins = parseOrigins(configuredOrigins);
        if (rpId.isBlank() != origins.isEmpty()) {
            throw new IllegalStateException("Configure both SHIPYARD_PASSKEY_RP_ID and SHIPYARD_PASSKEY_ORIGINS to enable passkeys");
        }
        this.enabled = !rpId.isBlank();
        if (enabled) {
            validateRpId(rpId);
            origins.forEach(origin -> validateOrigin(origin, rpId));
            RelyingPartyIdentity identity = RelyingPartyIdentity.builder().id(rpId).name("Shipyard").build();
            this.relyingParty = RelyingParty.builder()
                    .identity(identity)
                    .credentialRepository(this)
                    .origins(origins)
                    .build();
        } else {
            this.relyingParty = null;
        }
    }

    public boolean enabled() {
        return enabled;
    }

    public List<PasskeySummary> list(String username) {
        requireEnabled();
        return jdbc.query("""
                SELECT c.id, c.name, c.created_at, c.last_used_at
                FROM passkey_credentials c
                JOIN users u ON u.id = c.user_id
                WHERE u.username = ?
                ORDER BY c.created_at DESC, c.id
                """, (rs, row) -> new PasskeySummary(rs.getString("id"), rs.getString("name"),
                rs.getString("created_at"), rs.getString("last_used_at")), username);
    }

    public Map<String, Object> registrationOptions(String username) {
        requireEnabled();
        User user = users.findByUsername(username).orElseThrow(() -> new NotFoundException("User not found"));
        ByteArray userHandle = userHandle(user.id());
        UserIdentity identity = UserIdentity.builder()
                .name(user.username())
                .displayName(user.username())
                .id(userHandle)
                .build();
        PublicKeyCredentialCreationOptions request = relyingParty.startRegistration(
                StartRegistrationOptions.builder()
                        .user(identity)
                        .authenticatorSelection(AuthenticatorSelectionCriteria.builder()
                                .residentKey(ResidentKeyRequirement.REQUIRED)
                                .userVerification(UserVerificationRequirement.REQUIRED)
                                .build())
                        .build());

        try {
            String challengeId = saveChallenge(REGISTRATION, username, request.toJson());
            return optionsResponse(challengeId, request.toCredentialsCreateJson());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize WebAuthn registration options", e);
        }
    }

    public PasskeySummary finishRegistration(String username, RegistrationFinish body) {
        requireEnabled();
        if (body == null || body.challengeId() == null || body.credential() == null) {
            throw new BadRequestException("A challenge ID and credential response are required");
        }
        Challenge challenge = consumeChallenge(body.challengeId(), REGISTRATION);
        if (!username.equals(challenge.username())) {
            throw new BadRequestException("Passkey registration challenge does not match the signed-in user");
        }
        User user = users.findByUsername(username).orElseThrow(() -> new NotFoundException("User not found"));
        String name = normalizeCredentialName(body.name());

        RegistrationResult result;
        try {
            PublicKeyCredentialCreationOptions request = PublicKeyCredentialCreationOptions.fromJson(challenge.requestJson());
            PublicKeyCredential<AuthenticatorAttestationResponse, ClientRegistrationExtensionOutputs> response =
                    parseRegistrationResponse(body.credential());
            result = relyingParty.finishRegistration(FinishRegistrationOptions.builder()
                    .request(request)
                    .response(response)
                    .build());
        } catch (RegistrationFailedException | java.io.IOException | RuntimeException e) {
            throw new BadRequestException("Passkey registration could not be verified");
        }

        RegisteredCredential credential = RegisteredCredential.builder()
                .credentialId(result.getKeyId().getId())
                .userHandle(userHandle(user.id()))
                .publicKeyCose(result.getPublicKeyCose())
                .signatureCount(result.getSignatureCount())
                .build();
        String id = Ids.uuid();
        String createdAt = Instant.now().toString();
        try {
            jdbc.update("""
                    INSERT INTO passkey_credentials
                        (id, user_id, credential_id, user_handle, public_key_cose, signature_count, name, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, id, user.id(), credential.getCredentialId().getBase64Url(),
                    credential.getUserHandle().getBase64Url(), credential.getPublicKeyCose().getBase64Url(),
                    credential.getSignatureCount(), name, createdAt);
        } catch (DuplicateKeyException e) {
            throw new ConflictException("This passkey is already registered");
        }
        return new PasskeySummary(id, name, createdAt, null);
    }

    public void delete(String username, String id) {
        requireEnabled();
        int deleted = jdbc.update("""
                DELETE FROM passkey_credentials
                WHERE id = ? AND user_id = (SELECT id FROM users WHERE username = ?)
                """, id, username);
        if (deleted == 0) throw new NotFoundException("Passkey not found");
    }

    public Map<String, Object> assertionOptions(String requestedUsername) {
        requireEnabled();
        String username = requestedUsername == null || requestedUsername.isBlank() ? null : requestedUsername.strip();
        if (username != null && (users.findByUsername(username).isEmpty() || getCredentialIdsForUsername(username).isEmpty())) {
            throw new BadRequestException("No passkeys are available for that account");
        }

        StartAssertionOptions.StartAssertionOptionsBuilder options = StartAssertionOptions.builder()
                .userVerification(UserVerificationRequirement.REQUIRED);
        if (username != null) options.username(username);
        AssertionRequest request = relyingParty.startAssertion(options.build());
        try {
            String challengeId = saveChallenge(ASSERTION, username, request.toJson());
            return optionsResponse(challengeId, request.toCredentialsGetJson());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize WebAuthn assertion options", e);
        }
    }

    public String finishAssertion(AssertionFinish body) {
        requireEnabled();
        if (body == null || body.challengeId() == null || body.credential() == null) {
            throw new BadRequestException("A challenge ID and credential response are required");
        }
        Challenge challenge = consumeChallenge(body.challengeId(), ASSERTION);
        AssertionResult result;
        try {
            AssertionRequest request = AssertionRequest.fromJson(challenge.requestJson());
            PublicKeyCredential<AuthenticatorAssertionResponse, ClientAssertionExtensionOutputs> response =
                    parseAssertionResponse(body.credential());
            result = relyingParty.finishAssertion(FinishAssertionOptions.builder()
                    .request(request)
                    .response(response)
                    .build());
        } catch (AssertionFailedException | java.io.IOException | RuntimeException e) {
            throw new BadRequestException("Passkey sign-in could not be verified");
        }
        if (!result.isSuccess() || (challenge.username() != null && !challenge.username().equals(result.getUsername()))) {
            throw new BadRequestException("Passkey sign-in could not be verified");
        }

        String credentialId = result.getCredential().getCredentialId().getBase64Url();
        int updated = jdbc.update("""
                UPDATE passkey_credentials
                SET signature_count = ?, last_used_at = ?
                WHERE credential_id = ?
                """, result.getSignatureCount(), Instant.now().toString(), credentialId);
        if (updated != 1) throw new BadRequestException("Passkey is no longer available");
        return result.getUsername();
    }

    @Override
    public Set<PublicKeyCredentialDescriptor> getCredentialIdsForUsername(String username) {
        return new LinkedHashSet<>(jdbc.query("""
                SELECT c.credential_id
                FROM passkey_credentials c
                JOIN users u ON u.id = c.user_id
                WHERE u.username = ?
                """, (rs, row) -> PublicKeyCredentialDescriptor.builder()
                .id(decode(rs.getString("credential_id")))
                .build(), username));
    }

    @Override
    public Optional<ByteArray> getUserHandleForUsername(String username) {
        return users.findByUsername(username).map(user -> userHandle(user.id()));
    }

    @Override
    public Optional<String> getUsernameForUserHandle(ByteArray userHandle) {
        String id = new String(userHandle.getBytes(), StandardCharsets.UTF_8);
        return users.findById(id).map(User::username);
    }

    @Override
    public Optional<RegisteredCredential> lookup(ByteArray credentialId, ByteArray userHandle) {
        return jdbc.query("""
                SELECT credential_id, user_handle, public_key_cose, signature_count
                FROM passkey_credentials
                WHERE credential_id = ? AND user_handle = ?
                """, CREDENTIAL_MAPPER, credentialId.getBase64Url(), userHandle.getBase64Url())
                .stream().findFirst().map(PasskeyService::registeredCredential);
    }

    @Override
    public Set<RegisteredCredential> lookupAll(ByteArray credentialId) {
        return new LinkedHashSet<>(jdbc.query("""
                SELECT credential_id, user_handle, public_key_cose, signature_count
                FROM passkey_credentials
                WHERE credential_id = ?
                """, CREDENTIAL_MAPPER, credentialId.getBase64Url()).stream()
                .map(PasskeyService::registeredCredential).toList());
    }

    private String saveChallenge(String ceremony, String username, String requestJson) {
        long now = System.currentTimeMillis();
        jdbc.update("DELETE FROM passkey_challenges WHERE expires_at <= ?", now);
        String id = Ids.uuid();
        jdbc.update("""
                INSERT INTO passkey_challenges (id, ceremony, username, request_json, expires_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, id, ceremony, username, requestJson, now + CHALLENGE_LIFETIME_MILLIS, Instant.now().toString());
        return id;
    }

    /** Read and delete the challenge before verification so every attempt, including failures, is one-time. */
    private Challenge consumeChallenge(String id, String ceremony) {
        if (id == null || id.isBlank()) throw new BadRequestException("Passkey challenge expired or already used");
        long now = System.currentTimeMillis();
        List<Challenge> matches = jdbc.query("""
                SELECT username, request_json
                FROM passkey_challenges
                WHERE id = ? AND ceremony = ? AND expires_at > ?
                """, (rs, row) -> new Challenge(rs.getString("username"), rs.getString("request_json")), id, ceremony, now);
        if (matches.isEmpty()) throw new BadRequestException("Passkey challenge expired or already used");
        int deleted = jdbc.update("DELETE FROM passkey_challenges WHERE id = ? AND ceremony = ? AND expires_at > ?", id, ceremony, now);
        if (deleted != 1) throw new BadRequestException("Passkey challenge expired or already used");
        return matches.get(0);
    }

    private Map<String, Object> optionsResponse(String challengeId, String json) {
        try {
            JsonNode options = mapper.readTree(json);
            return Map.of("challengeId", challengeId, "options", options);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize WebAuthn options", e);
        }
    }

    private PublicKeyCredential<AuthenticatorAttestationResponse, ClientRegistrationExtensionOutputs>
            parseRegistrationResponse(Map<String, Object> credential) throws java.io.IOException {
        return PublicKeyCredential.parseRegistrationResponseJson(mapper.writeValueAsString(credential));
    }

    private PublicKeyCredential<AuthenticatorAssertionResponse, ClientAssertionExtensionOutputs>
            parseAssertionResponse(Map<String, Object> credential) throws java.io.IOException {
        return PublicKeyCredential.parseAssertionResponseJson(mapper.writeValueAsString(credential));
    }

    private static RegisteredCredential registeredCredential(CredentialRow row) {
        return RegisteredCredential.builder()
                .credentialId(decode(row.credentialId()))
                .userHandle(decode(row.userHandle()))
                .publicKeyCose(decode(row.publicKeyCose()))
                .signatureCount(row.signatureCount())
                .build();
    }

    private static ByteArray userHandle(String userId) {
        return new ByteArray(userId.getBytes(StandardCharsets.UTF_8));
    }

    private static ByteArray decode(String encoded) {
        try {
            return ByteArray.fromBase64Url(encoded);
        } catch (Base64UrlException e) {
            throw new IllegalStateException("Invalid stored passkey data", e);
        }
    }

    private static String normalizeCredentialName(String value) {
        if (value == null || value.isBlank()) return "Passkey";
        String name = value.strip();
        if (name.length() > 80) throw new BadRequestException("Passkey name must be 80 characters or fewer");
        return name;
    }

    private void requireEnabled() {
        if (!enabled) throw new BadRequestException("Passkeys are not configured on this Shipyard server");
    }

    private static Set<String> parseOrigins(String configuredOrigins) {
        if (configuredOrigins == null || configuredOrigins.isBlank()) return Set.of();
        Set<String> origins = new LinkedHashSet<>();
        for (String candidate : configuredOrigins.split(",")) {
            String origin = candidate.strip();
            if (origin.endsWith("/")) origin = origin.substring(0, origin.length() - 1);
            if (!origin.isBlank()) origins.add(origin.toLowerCase(Locale.ROOT));
        }
        return Set.copyOf(origins);
    }

    private static void validateRpId(String rpId) {
        if (!rpId.matches("[a-z0-9.-]+") || rpId.startsWith(".") || rpId.endsWith(".") || rpId.contains("..")) {
            throw new IllegalStateException("SHIPYARD_PASSKEY_RP_ID must be a hostname, without a scheme, port or trailing dot");
        }
    }

    private static void validateOrigin(String origin, String rpId) {
        URI uri;
        try {
            uri = URI.create(origin);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Invalid origin in SHIPYARD_PASSKEY_ORIGINS", e);
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || (uri.getRawPath() != null && !uri.getRawPath().isEmpty())) {
            throw new IllegalStateException("SHIPYARD_PASSKEY_ORIGINS must contain exact origins, without paths or trailing slashes");
        }
        String normalizedHost = host.toLowerCase(Locale.ROOT);
        if (!normalizedHost.equals(rpId) && !normalizedHost.endsWith("." + rpId)) {
            throw new IllegalStateException("Every passkey origin host must match or be a subdomain of SHIPYARD_PASSKEY_RP_ID");
        }
        if (!"https".equalsIgnoreCase(scheme) && !("http".equalsIgnoreCase(scheme) && "localhost".equals(normalizedHost))) {
            throw new IllegalStateException("Passkeys require HTTPS origins; HTTP is supported only for localhost development");
        }
    }

    public record PasskeySummary(String id, String name, String createdAt, String lastUsedAt) {}
    public record RegistrationFinish(String challengeId, Map<String, Object> credential, String name) {}
    public record AssertionFinish(String challengeId, Map<String, Object> credential) {}
    private record Challenge(String username, String requestJson) {}
    private record CredentialRow(String credentialId, String userHandle, String publicKeyCose, long signatureCount) {}
}
