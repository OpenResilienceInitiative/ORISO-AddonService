package org.oriso.addonservice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.oriso.addonservice.discovery.AddonDiscovery;
import org.oriso.addonservice.enablement.EnablementService;
import org.oriso.addonservice.security.Caller;
import org.oriso.addonservice.token.AddonTokenIssuer;
import org.oriso.addonservice.token.TechnicalClientToken;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** An add-on's own token (POST /addons/service-token) and what it may do with it. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ServiceAccessIntegrationTest {

  private static final String SECRET = "demo-secret-of-at-least-thirty-two-characters";
  private static final FakeAddon ADDON = start(FakeAddon::new);
  private static final FakeCore CORE = start(FakeCore::new);

  @Autowired MockMvc mvc;
  @Autowired AddonDiscovery discovery;
  @Autowired EnablementService enablement;
  @Autowired AddonTokenIssuer issuer;
  @Autowired TechnicalClientToken technicalToken;
  @Autowired JdbcTemplate jdbc;
  @Autowired JsonMapper json;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("addons.discovery.static-addons", () -> ADDON.baseUrl().toString());
    registry.add("addons.user-service.base-url", () -> CORE.baseUrl().toString());
    registry.add("addons.technical-client.token-url", () -> CORE.baseUrl() + "/token");
    registry.add("addons.technical-client.client-secret", () -> "secret");
    registry.add("addons.service-access.static-secrets.demo", () -> SECRET);
    registry.add("addons.service-access.static-secrets.short", () -> "too-short");
    registry.add("addons.service-access.notifications-per-day", () -> 3);
  }

  @AfterAll
  static void stop() {
    ADDON.close();
    CORE.close();
  }

  @BeforeEach
  void setUp() {
    jdbc.update("delete from addon_audit_entry");
    discovery.refresh();
    technicalToken.invalidate();
    CORE.lastNotification.clear();
    CORE.notificationStatus = 201;
    CORE.lastAudienceRequest.clear();
    CORE.audienceStatus = 200;
    enablement.setGlobal("demo", true, "test");
    enablement.setForTenant("demo", 1L, true, "test");
    enablement.setForTenant("demo", 2L, false, "test");
  }

  private MockHttpServletRequestBuilder exchange(String credential, String body) {
    var request = post("/addons/service-token").contentType(MediaType.APPLICATION_JSON).content(body);
    return credential == null ? request : request.header("Authorization", "Bearer " + credential);
  }

  private String ownToken(long tenantId) throws Exception {
    var answer =
        mvc.perform(exchange(SECRET, "{\"tenantId\": " + tenantId + "}"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return "Bearer " + json.readTree(answer).get("token").asString();
  }

  private static String toUser(String userId) {
    return """
        { "recipient": "user", "userId": "%s", "appId": "client-page", "important": true,
          "title": { "de": "Ihre Meinung ist gefragt" },
          "text": { "de": "Ein halbes Jahr ist vergangen." },
          "target": { "slot": "asker.navigation" } }
        """
        .formatted(userId);
  }

  private static MockHttpServletRequestBuilder notify(String token, String body) {
    return post("/addons/host/notifications")
        .header("Authorization", token)
        .contentType(MediaType.APPLICATION_JSON)
        .content(body);
  }

  @Test
  void exchangesTheAddonsSecretForAShortTokenOfItsOwn() throws Exception {
    mvc.perform(exchange(SECRET, "{\"tenantId\": 1}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.expiresIn").value(300));
  }

  @Test
  void refusesUnknownCredentialsAndTrägerWhereTheAddonIsOff() throws Exception {
    mvc.perform(exchange(null, "{\"tenantId\": 1}")).andExpect(status().isUnauthorized());
    mvc.perform(exchange("wrong", "{\"tenantId\": 1}")).andExpect(status().isUnauthorized());
    mvc.perform(exchange("too-short", "{\"tenantId\": 1}")).andExpect(status().isUnauthorized());
    mvc.perform(exchange(SECRET, "{\"tenantId\": 2}")).andExpect(status().isForbidden());
    mvc.perform(exchange(SECRET, "{}")).andExpect(status().isBadRequest());
  }

  @Test
  void notifiesAUserByIdAndRecordsIt() throws Exception {
    mvc.perform(notify(ownToken(1), toUser("asker-7")))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.id").value("n-1"));

    JsonNode sent = json.readTree(CORE.lastNotification.get("body"));
    assertThat(sent.get("userId").asString()).isEqualTo("asker-7");
    assertThat(sent.get("tenantId").asLong()).isEqualTo(1L);
    assertThat(sent.get("addon").asString()).isEqualTo("demo");
    var audit =
        jdbc.queryForMap("select action, actor_id, subject_id, tenant_id from addon_audit_entry");
    assertThat(audit.get("action")).isEqualTo("addon.notification.sent");
    assertThat(audit.get("actor_id")).isEqualTo("addon:demo");
    assertThat(audit.get("subject_id")).isEqualTo("asker-7");
  }

  @Test
  void theOwnTokenReachesNothingThatBelongsToAUser() throws Exception {
    String token = ownToken(1);
    mvc.perform(notify(token, toUser("asker-7").replace("\"recipient\": \"user\"", "\"recipient\": \"self\"")))
        .andExpect(status().isForbidden());
    mvc.perform(get("/addons/host/context").header("Authorization", token)).andExpect(status().isForbidden());
    mvc.perform(
            post("/addons/host/audit")
                .header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{ \"action\": \"x\", \"summary\": { \"de\": \"x\" } }"))
        .andExpect(status().isForbidden());
    mvc.perform(get("/addons/host/settings").header("Authorization", token)).andExpect(status().isOk());
  }

  @Test
  void aUsersTokenCannotNameARecipientById() throws Exception {
    var caller = new Caller("asker-7", "client", Set.of("user"), 1L, "keycloak-token");
    String token = "Bearer " + issuer.issue("demo", caller, null);
    mvc.perform(notify(token, toUser("someone-else"))).andExpect(status().isForbidden());
    assertThat(CORE.lastNotification).isEmpty();
  }

  @Test
  void needsAUserIdAndNoSession() throws Exception {
    String token = ownToken(1);
    mvc.perform(notify(token, toUser("not an id"))).andExpect(status().isBadRequest());
    mvc.perform(notify(token, toUser("c-1").replace("client-page", "case-panel").replace("asker.navigation", "consultant.session")))
        .andExpect(status().isBadRequest());
  }

  @Test
  void stopsAtTheDailyLimitAndCountsOnlyWhatWasDelivered() throws Exception {
    // A Träger of its own: the count lives as long as the application context.
    enablement.setForTenant("demo", 3L, true, "test");
    String token = ownToken(3);
    CORE.notificationStatus = 400;
    mvc.perform(notify(token, toUser("asker-7"))).andExpect(status().isBadGateway());
    CORE.notificationStatus = 201;
    for (int i = 0; i < 3; i++) {
      mvc.perform(notify(token, toUser("asker-7"))).andExpect(status().isAccepted());
    }
    mvc.perform(notify(token, toUser("asker-7"))).andExpect(status().isTooManyRequests());
  }

  private static MockHttpServletRequestBuilder audience(String token, String criteria) {
    return get(java.net.URI.create("/addons/host/audience?" + criteria)).header("Authorization", token);
  }

  @Test
  void findsTheUsersOfItsTrägerAndRecordsTheQuery() throws Exception {
    mvc.perform(
            audience(
                ownToken(1),
                "role=asker&agencyId=3&agencyId=4&enquiryFrom=2026-11-17T00:00:00Z&enquiryUntil=2026-11-24T00:00:00Z&accepted=true&limit=2"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.total").value(3))
        .andExpect(jsonPath("$.userIds[1]").value("asker-8"))
        .andExpect(jsonPath("$.next").value("asker-8"));

    assertThat(CORE.lastAudienceRequest.get("uri"))
        .startsWith("/users/addon-context/audience?tenantId=1&")
        .contains("role=asker", "agencyId=3", "agencyId=4", "enquiryFrom=2026-11-17T00%3A00%3A00Z", "accepted=true", "limit=2");
    assertThat(CORE.lastAudienceRequest.get("authorization")).isEqualTo("Bearer service-token");
    var audit = jdbc.queryForMap("select action, actor_id, subject_id, tenant_id, summary_json from addon_audit_entry");
    assertThat(audit.get("action")).isEqualTo("addon.audience.queried");
    assertThat(audit.get("actor_id")).isEqualTo("addon:demo");
    assertThat(audit.get("subject_id")).isNull();
    assertThat(audit.get("tenant_id")).isEqualTo(1L);
    assertThat(audit.get("summary_json").toString()).contains("3 Personen", "accepted=true").doesNotContain("asker-7", "limit");
  }

  @Test
  void passesRegistrationDataOnAsTheValuesTheyAre() throws Exception {
    mvc.perform(
            audience(
                ownToken(1),
                "role=asker&ageFrom=18&ageTo=27&gender=FEMALE&relation=SELF_COUNSELLING&postcode=80&postcode=81"
                    + "&enquiry=false&appointmentsMin=1&groupChat=true&agencyTopic=Sucht%20%26%20Co&agencyRelation=SELF_COUNSELLING&agencyPostcode=8"
                    + "&email=true&topic=Alkohol%2C%20Tabak%20%26tenantId%3D2&topic=%7Bx%7D%2B"))
        .andExpect(status().isOk());

    var uri = java.net.URI.create(CORE.lastAudienceRequest.get("uri"));
    assertThat(uri.getRawQuery().split("&"))
        .containsExactlyInAnyOrder(
            "tenantId=1", "role=asker", "ageFrom=18", "ageTo=27", "gender=FEMALE", "relation=SELF_COUNSELLING",
            "postcode=80", "postcode=81", "enquiry=false", "appointmentsMin=1", "groupChat=true", "agencyTopic=Sucht%20%26%20Co",
            "agencyRelation=SELF_COUNSELLING", "agencyPostcode=8", "email=true", "topic=Alkohol%2C%20Tabak%20%26tenantId%3D2", "topic=%7Bx%7D%2B");
  }

  @Test
  void asksForBothRolesWhenTheyLastUsedThePlatform() throws Exception {
    for (String role : java.util.List.of("asker", "consultant")) {
      mvc.perform(audience(ownToken(1), "role=" + role + "&lastUsedFrom=2026-11-01T00:00:00Z&lastUsedUntil=2026-11-17T00:00:00Z"))
          .andExpect(status().isOk());
      assertThat(CORE.lastAudienceRequest.get("uri")).contains("role=" + role, "lastUsedFrom=2026-11-01", "lastUsedUntil=2026-11-17");
    }
  }

  @Test
  void refusesCriteriaItDoesNotKnowAndAnotherTräger() throws Exception {
    String token = ownToken(1);
    for (String criteria :
        java.util.List.of(
            "",
            "role=admin",
            "role=asker&tenantId=2",
            "role=asker&enquiryfrom=2026-11-17T00:00:00Z",
            "role=asker&enquiryFrom=yesterday",
            "role=consultant&lastUsedUntil=28",
            "role=asker&role=consultant",
            "role=asker&agencyId=x",
            "role=asker&accepted=maybe",
            "role=asker&limit=1001",
            "role=asker&postcode=8%25",
            "role=asker&ageFrom=-1",
            "role=asker&gender=a%20b",
            "role=asker&email=1",
            "role=asker&activeCasesMin=1",
            "role=asker&appointmentsMin=-1",
            "role=consultant&enquiry=true",
            "role=consultant&email=true",
            "role=consultant&topic=Alkohol",
            "role=consultant&accepted=true")) {
      mvc.perform(audience(token, criteria)).andExpect(status().isBadRequest());
    }
    assertThat(CORE.lastAudienceRequest).isEmpty();
    assertThat(jdbc.queryForObject("select count(*) from addon_audit_entry", Long.class)).isZero();
  }

  @Test
  void aUsersTokenCannotQueryAnAudience() throws Exception {
    var admin = new Caller("admin-1", "admin", Set.of("tenant-admin"), 1L, "keycloak-token");
    mvc.perform(audience("Bearer " + issuer.issue("demo", admin, null), "role=asker")).andExpect(status().isForbidden());
    assertThat(CORE.lastAudienceRequest).isEmpty();
  }

  @Test
  void tellsWhenTheCoreCannotAnswerAnAudienceQuery() throws Exception {
    CORE.audienceStatus = 500;
    mvc.perform(audience(ownToken(1), "role=asker")).andExpect(status().isBadGateway());
    assertThat(jdbc.queryForObject("select count(*) from addon_audit_entry", Long.class)).isZero();
  }

  private interface Starter<T> {
    T start() throws Exception;
  }

  private static <T> T start(Starter<T> starter) {
    try {
      return starter.start();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}
