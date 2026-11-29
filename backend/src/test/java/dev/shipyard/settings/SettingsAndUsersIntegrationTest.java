package dev.shipyard.settings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.shipyard.runtime.ContainerRuntime;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Runtime settings (environment defaults, overrides, validation, reset, Caddy
 * preview, defaults for new applications) and user management (roles,
 * guards, and role changes or removals reaching existing sessions).
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SettingsAndUsersIntegrationTest {
    static Path dataDir;
    static Path repo;
    static MockHttpSession admin;
    static MockHttpSession developer;
    static String developerId;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @MockitoBean ContainerRuntime runtime;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        dataDir = Files.createTempDirectory("shipyard-settings-it");
        repo = Files.createTempDirectory("shipyard-settings-repo");
        Files.writeString(repo.resolve("index.html"), "<h1>hi</h1>");
        for (String[] cmd : new String[][] {{"init", "-q", "-b", "main"}, {"add", "."},
                {"-c", "user.email=t@example.com", "-c", "user.name=T", "commit", "-q", "-m", "first"}}) {
            var args = new java.util.ArrayList<>(java.util.List.of("git", "-C", repo.toString()));
            args.addAll(java.util.List.of(cmd));
            Process p = new ProcessBuilder(args).redirectErrorStream(true).start();
            p.waitFor(30, TimeUnit.SECONDS);
        }
        r.add("shipyard.data-dir", () -> dataDir.toString());
        r.add("shipyard.retain-deployments", () -> "7");
    }

    @Test
    @Order(1)
    void environmentProvidesTheDefaults() throws Exception {
        MvcResult r = mvc.perform(post("/api/auth/setup").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"admin\",\"password\":\"correct-horse-battery\"}")).andExpect(status().isOk()).andReturn();
        admin = (MockHttpSession) r.getRequest().getSession(false);

        mvc.perform(get("/api/settings").session(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.values.retainDeployments").value(7))
                .andExpect(jsonPath("$.defaults.retainDeployments").value(7))
                .andExpect(jsonPath("$.values.concurrentDeployments").value(2))
                .andExpect(jsonPath("$.overridden").isEmpty())
                .andExpect(jsonPath("$.environment.https").value(false));
        mvc.perform(get("/api/auth/status").session(admin)).andExpect(jsonPath("$.role").value("ADMINISTRATOR"));
    }

    @Test
    @Order(2)
    void savedValuesOverrideAndResetRestoresTheDefault() throws Exception {
        json(patch("/api/settings"), admin, "{\"retainDeployments\":25,\"baseDomain\":\" Apps.Example.COM. \"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.values.retainDeployments").value(25))
                .andExpect(jsonPath("$.values.baseDomain").value("apps.example.com"))
                .andExpect(jsonPath("$.defaults.retainDeployments").value(7))
                .andExpect(jsonPath("$.overridden.length()").value(2));
        mvc.perform(get("/api/platform/info").session(admin)).andExpect(jsonPath("$.retainDeployments").value(25))
                .andExpect(jsonPath("$.baseDomain").value("apps.example.com"));

        json(patch("/api/settings"), admin, "{\"retainDeployments\":null,\"baseDomain\":null}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.values.retainDeployments").value(7))
                .andExpect(jsonPath("$.values.baseDomain").value(""))
                .andExpect(jsonPath("$.overridden").isEmpty());
    }

    @Test
    @Order(3)
    void invalidSettingsAreRejectedWithoutSavingAnything() throws Exception {
        json(patch("/api/settings"), admin, "{\"concurrentDeployments\":0}").andExpect(status().isBadRequest());
        json(patch("/api/settings"), admin, "{\"noSuchSetting\":1}").andExpect(status().isBadRequest());
        json(patch("/api/settings"), admin, "{\"baseDomain\":\"not a domain\"}").andExpect(status().isBadRequest());
        // The default must fit under the maximum, which is validated together with it.
        json(patch("/api/settings"), admin, "{\"retainDeployments\":30,\"defaultMemoryLimitMb\":9000}").andExpect(status().isBadRequest());
        mvc.perform(get("/api/settings").session(admin)).andExpect(jsonPath("$.values.retainDeployments").value(7))
                .andExpect(jsonPath("$.overridden").isEmpty());
    }

    @Test
    @Order(4)
    void caddyPreviewShowsTheChangeWithoutApplyingIt() throws Exception {
        JsonNode preview = body(json(post("/api/settings/caddy-preview"), admin, "{\"platformDomain\":\"ship.example.org\"}")
                .andExpect(status().isOk()));
        assertThat(preview.get("proposed").asText()).contains("ship.example.org");
        assertThat(preview.get("current").asText()).doesNotContain("ship.example.org");
        mvc.perform(get("/api/settings").session(admin)).andExpect(jsonPath("$.values.platformDomain").value(""));
    }

    @Test
    @Order(5)
    void newApplicationsUseTheConfiguredDefaultsAndLimits() throws Exception {
        json(patch("/api/settings"), admin, "{\"allowLocalRepositories\":true,\"defaultAutoRollback\":false,"
                + "\"defaultCpuLimit\":0.5,\"defaultMemoryLimitMb\":256,\"maxCpuLimit\":2}").andExpect(status().isOk());
        String app = "{\"name\":\"%s\",\"repository\":\"file://" + repo + "\",\"branch\":\"main\",\"autoDeploy\":false,\"deployNow\":false%s}";

        json(post("/api/applications"), admin, app.formatted("Defaults", "")).andExpect(status().isCreated())
                .andExpect(jsonPath("$.autoRollback").value(false))
                .andExpect(jsonPath("$.service.cpuLimit").value(0.5))
                .andExpect(jsonPath("$.service.memoryLimitMb").value(256));
        json(post("/api/applications"), admin, app.formatted("Too big", ",\"service\":{\"cpuLimit\":4}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @Order(6)
    void developersManageApplicationsButNotThePlatform() throws Exception {
        JsonNode created = body(json(post("/api/users"), admin, "{\"username\":\"dev\",\"password\":\"developer-password\",\"role\":\"DEVELOPER\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.role").value("DEVELOPER")));
        developerId = created.get("id").asText();
        json(post("/api/users"), admin, "{\"username\":\"dev\",\"password\":\"developer-password\",\"role\":\"DEVELOPER\"}")
                .andExpect(status().isConflict());

        MvcResult r = json(post("/api/auth/login"), null, "{\"username\":\"dev\",\"password\":\"developer-password\"}")
                .andExpect(status().isOk()).andReturn();
        developer = (MockHttpSession) r.getRequest().getSession(false);

        mvc.perform(get("/api/applications").session(developer)).andExpect(status().isOk());
        mvc.perform(get("/api/settings").session(developer)).andExpect(status().isOk());
        json(patch("/api/settings"), developer, "{\"retainDeployments\":3}").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("Only administrators can do this"));
        mvc.perform(get("/api/users").session(developer)).andExpect(status().isForbidden());
        mvc.perform(post("/api/platform/build-cache/clear").with(csrf()).session(developer)).andExpect(status().isForbidden());

        mvc.perform(get("/api/users").session(admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.username == 'dev')].lastLoginAt").isNotEmpty());
    }

    @Test
    @Order(7)
    void roleChangesReachExistingSessions() throws Exception {
        json(patch("/api/users/" + developerId), admin, "{\"role\":\"ADMINISTRATOR\"}").andExpect(status().isOk());
        mvc.perform(get("/api/users").session(developer)).andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").session(developer)).andExpect(jsonPath("$.role").value("ADMINISTRATOR"));

        json(patch("/api/users/" + developerId), admin, "{\"role\":\"DEVELOPER\"}").andExpect(status().isOk());
        mvc.perform(get("/api/users").session(developer)).andExpect(status().isForbidden());
    }

    @Test
    @Order(8)
    void thePlatformKeepsAnAdministratorAndYouCannotRemoveYourself() throws Exception {
        String adminId = body(mvc.perform(get("/api/users").session(admin))).findValues("id").stream()
                .filter(n -> !n.asText().equals(developerId)).findFirst().orElseThrow().asText();
        json(patch("/api/users/" + adminId), admin, "{\"role\":\"DEVELOPER\"}").andExpect(status().isBadRequest());
        mvc.perform(delete("/api/users/" + adminId).with(csrf()).session(admin)).andExpect(status().isBadRequest());
        json(post("/api/users/" + developerId + "/password"), admin, "{\"password\":\"short\"}").andExpect(status().isBadRequest());
        json(post("/api/users/" + developerId + "/password"), admin, "{\"password\":\"a-brand-new-password\"}").andExpect(status().isNoContent());
        json(post("/api/auth/login"), null, "{\"username\":\"dev\",\"password\":\"a-brand-new-password\"}").andExpect(status().isOk());
        json(post("/api/users"), admin, "{\"username\":\"x\",\"password\":\"long-enough-pass\",\"role\":\"OWNER\"}").andExpect(status().isBadRequest());
    }

    @Test
    @Order(9)
    void removedUsersAreSignedOut() throws Exception {
        mvc.perform(delete("/api/users/" + developerId).with(csrf()).session(admin)).andExpect(status().isNoContent());
        mvc.perform(get("/api/applications").session(developer)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("Your account was removed"));
        mvc.perform(get("/api/users").session(admin)).andExpect(jsonPath("$.length()").value(1));
    }

    private org.springframework.test.web.servlet.ResultActions json(MockHttpServletRequestBuilder req, MockHttpSession session, String body) throws Exception {
        req = req.with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body);
        if (session != null) req = req.session(session);
        return mvc.perform(req);
    }

    private JsonNode body(org.springframework.test.web.servlet.ResultActions r) throws Exception {
        return mapper.readTree(r.andReturn().getResponse().getContentAsString());
    }
}
