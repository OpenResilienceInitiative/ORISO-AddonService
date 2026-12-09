package org.oriso.addonservice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.oriso.addonservice.discovery.AddonDiscovery;
import org.oriso.addonservice.enablement.AddonEnablementRepository;
import org.oriso.addonservice.enablement.EnablementService;
import org.oriso.addonservice.security.AgencyMembership;
import org.oriso.addonservice.token.AddonTokenIssuer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Admin pages for the whole platform: SuperAdmins, the global switch, no Träger switch. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PlatformAdminPageIntegrationTest {

  private static final String MANIFEST =
      """
      {
        "name": "%s", "version": "0.1.0", "contract": "oriso-addon/v1", "react": "^19",
        "ui": "/ui/entry.js",
        "apps": [
          { "id": "editor", "title": { "de": "Befragungen" }, "slots": ["admin.navigation"], "admin": "platform" },
          { "id": "settings", "title": { "de": "Einstellungen" }, "slots": ["admin.page"] },
          { "id": "survey", "title": { "de": "Fragebögen" }, "slots": ["asker.navigation"] }
        ]
      }
      """;

  private static final FakeAddon ADDON = start();

  @Autowired MockMvc mvc;
  @Autowired AddonDiscovery discovery;
  @Autowired EnablementService enablement;
  @Autowired AddonEnablementRepository repository;
  @Autowired AddonTokenIssuer issuer;
  @MockitoBean AgencyMembership membership;

  @DynamicPropertySource
  static void addons(DynamicPropertyRegistry registry) {
    registry.add("addons.discovery.static-addons", () -> ADDON.baseUrl().toString());
  }

  private static FakeAddon start() {
    try {
      return new FakeAddon("surveys", MANIFEST);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @AfterAll
  static void stop() {
    ADDON.close();
  }

  @BeforeEach
  void setUp() {
    repository.deleteAll();
    enablement.setGlobal("surveys", true, "test");
    discovery.refresh();
  }

  private static JwtRequestPostProcessor user(long tenantId, String... roles) {
    return jwt().jwt(
            j ->
                j.subject("admin-1")
                    .claim("tenantId", tenantId)
                    .claim("realm_access", Map.of("roles", List.of(roles))));
  }

  private static JwtRequestPostProcessor superAdmin() {
    return user(0, "tenant-admin");
  }

  @Test
  void aSuperAdminSeesThePlatformPageOnceTheAddOnIsOnGlobally() throws Exception {
    mvc.perform(get("/addons/registry").with(superAdmin()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.addons[0].name").value("surveys"))
        .andExpect(jsonPath("$.addons[0].apps.length()").value(1))
        .andExpect(jsonPath("$.addons[0].apps[0].id").value("editor"))
        .andExpect(jsonPath("$.addons[0].apps[0].slots[0]").value("admin.navigation"));

    enablement.setGlobal("surveys", false, "test");
    mvc.perform(get("/addons/registry").with(superAdmin())).andExpect(jsonPath("$.addons").isEmpty());
  }

  @Test
  void theAdminsOfATraegerNeverSeeThePlatformPage() throws Exception {
    mvc.perform(get("/addons/registry").with(user(1, "tenant-admin"))).andExpect(jsonPath("$.addons").isEmpty());

    enablement.setForTenant("surveys", 1L, true, "test");
    mvc.perform(get("/addons/registry").with(user(1, "tenant-admin")))
        .andExpect(jsonPath("$.addons[0].apps.length()").value(1))
        .andExpect(jsonPath("$.addons[0].apps[0].id").value("settings"));
  }

  @Test
  void aSuperAdminCallsTheApiWithThePlatformAdminLevel() throws Exception {
    mvc.perform(get("/addons/surveys/api/questionnaires").with(superAdmin())).andExpect(status().isCreated());

    Jwt token = decode(ADDON.lastRequest.get("header:authorization"));
    assertThat(token.getClaimAsString("adminLevel")).isEqualTo("platform");
    assertThat(((Number) token.getClaim("tenantId")).longValue()).isZero();

    enablement.setGlobal("surveys", false, "test");
    mvc.perform(get("/addons/surveys/api/questionnaires").with(superAdmin())).andExpect(status().isForbidden());
  }

  @Test
  void otherCallersStillNeedTheTraegerSwitch() throws Exception {
    mvc.perform(get("/addons/surveys/api/questionnaires").with(user(1, "tenant-admin")))
        .andExpect(status().isForbidden());
    mvc.perform(get("/addons/surveys/api/questionnaires").with(user(0, "agency-admin")))
        .andExpect(status().isForbidden());

    enablement.setForTenant("surveys", 1L, true, "test");
    mvc.perform(get("/addons/surveys/api/questionnaires").with(user(1, "tenant-admin")))
        .andExpect(status().isCreated());
    assertThat(decode(ADDON.lastRequest.get("header:authorization")).getClaimAsString("adminLevel"))
        .isEqualTo("tenant");

    mvc.perform(get("/addons/surveys/api/questionnaires").with(user(1, "user"))).andExpect(status().isCreated());
    assertThat(decode(ADDON.lastRequest.get("header:authorization")).hasClaim("adminLevel")).isFalse();
  }

  private Jwt decode(String authorization) throws Exception {
    RSAKey key = (RSAKey) JWKSet.parse(issuer.publicJwks()).getKeys().getFirst();
    return NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey())
        .build()
        .decode(authorization.substring("Bearer ".length()));
  }
}
