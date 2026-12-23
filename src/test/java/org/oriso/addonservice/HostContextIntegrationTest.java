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
import org.oriso.addonservice.security.AgencyMembership;
import org.oriso.addonservice.security.Caller;
import org.oriso.addonservice.security.SessionAccess;
import org.oriso.addonservice.token.AddonTokenIssuer;
import org.oriso.addonservice.token.TechnicalClientToken;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

/** Host API: core gates, context and notifications to the counsellors of a client. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class HostContextIntegrationTest {

  private static final FakeAddon ADDON = start(() -> new FakeAddon());
  private static final FakeAddon RECORDS =
      start(() -> new FakeAddon("records", FakeAddon.MANIFEST.replace("\"events\"", "\"context\": [\"client.profile\"], \"events\"")));
  private static final FakeCore CORE = start(FakeCore::new);

  @Autowired MockMvc mvc;
  @Autowired AddonDiscovery discovery;
  @Autowired AddonTokenIssuer issuer;
  @Autowired TechnicalClientToken technicalToken;
  @Autowired JsonMapper json;
  @Autowired org.oriso.addonservice.enablement.EnablementService enablement;
  @MockitoBean AgencyMembership membership;
  @MockitoBean SessionAccess sessions;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("addons.discovery.static-addons", () -> ADDON.baseUrl() + "," + RECORDS.baseUrl());
    registry.add("addons.user-service.base-url", () -> CORE.baseUrl().toString());
    registry.add("addons.user-service.context-cache-ttl", () -> "0s");
    registry.add("addons.tenant-service.base-url", () -> CORE.baseUrl().toString());
    registry.add("addons.technical-client.token-url", () -> CORE.baseUrl() + "/token");
    registry.add("addons.technical-client.client-secret", () -> "secret");
  }

  @AfterAll
  static void stop() {
    ADDON.close();
    RECORDS.close();
    CORE.close();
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

  private static final String ASKER_CONTEXT =
      """
      { "userId": "asker-7", "type": "asker", "agencyIds": [10, 20],
        "sessions": [
          { "id": 42, "agencyId": 10, "consultantId": "consultant-1", "status": "IN_PROGRESS" },
          { "id": 43, "agencyId": 10, "consultantId": "consultant-2", "status": "IN_PROGRESS" },
          { "id": 51, "agencyId": 20, "consultantId": "consultant-3", "status": "IN_PROGRESS" },
          { "id": 52, "agencyId": 10, "consultantId": null, "status": "NEW" } ],
        "consultants": [
          { "id": "consultant-1", "username": "jane", "displayName": "Jane D" },
          { "id": "consultant-2", "username": "joe", "displayName": "Joe D" },
          { "id": "consultant-3", "username": "kim", "displayName": "Kim D" } ] }
      """;

  private static final Caller CONSULTANT =
      new Caller("consultant-1", "jane", Set.of("consultant"), 1L, "keycloak-token");
  private static final Caller ASKER = new Caller("asker-7", "client", Set.of("user"), 1L, "keycloak-token");

  @BeforeEach
  void setUp() {
    discovery.refresh();
    technicalToken.invalidate();
    CORE.notifications.clear();
    CORE.notificationStatus = 201;
    CORE.contextStatus = 200;
    CORE.contextBody = ASKER_CONTEXT;
    CORE.clientProfileStatus = 200;
    CORE.clientProfileBody = CLIENT_PROFILE;
    CORE.registrationStatus = 200;
    CORE.registrationBody = REGISTRATION;
  }

  private static final String REGISTRATION =
      """
      { "sessions": [
          { "sessionId": 42, "agencyId": 10, "consultingType": 1, "topic": { "id": 7, "name": "Alkohol" },
            "postcode": "80331", "age": "3", "state": "10", "userAge": 34, "gender": "female", "counsellingRelation": null },
          { "sessionId": 51, "agencyId": 20, "consultingType": 1, "topic": null,
            "postcode": "10115", "age": null, "state": null, "userAge": null, "gender": null, "counsellingRelation": null } ] }
      """;

  private static final String CLIENT_PROFILE =
      """
      { "sessionId": 42, "username": "ratsuchend-42", "displayName": null, "consultingType": 1,
        "topic": { "id": 7, "name": "Alkohol" }, "postcode": null, "age": "3", "state": "10" }
      """;

  private String token(Caller caller, Long agencyId, Long sessionId, String askerId) {
    return token("demo", caller, agencyId, sessionId, askerId);
  }

  private String token(String addon, Caller caller, Long agencyId, Long sessionId, String askerId) {
    return "Bearer " + issuer.issue(addon, caller, agencyId, sessionId, askerId);
  }

  @Test
  void passesTheClientProfileOfTheCaseToAnAddonThatAsksForIt() throws Exception {
    mvc.perform(get("/addons/host/context").header("Authorization", token("records", CONSULTANT, 10L, 42L, "asker-7")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.userId").value("asker-7"))
        .andExpect(jsonPath("$.sessions.length()").value(3))
        .andExpect(jsonPath("$.clientProfile.sessionId").value(42))
        .andExpect(jsonPath("$.clientProfile.username").value("ratsuchend-42"))
        .andExpect(jsonPath("$.clientProfile.topic.name").value("Alkohol"))
        .andExpect(jsonPath("$.clientProfile.age").value("3"))
        .andExpect(jsonPath("$.clientProfile.state").value("10"));
    assertThat(CORE.lastClientProfileRequest.get("uri"))
        .isEqualTo("/users/addon-context/client-profile?userId=asker-7&sessionId=42&tenantId=1");
    assertThat(CORE.lastClientProfileRequest.get("authorization")).isEqualTo("Bearer service-token");
  }

  @Test
  void passesNoClientProfileWithoutOptInOrOutsideACounsellorsCase() throws Exception {
    int before = CORE.clientProfileRequests.get();
    mvc.perform(get("/addons/host/context").header("Authorization", token(CONSULTANT, 10L, 42L, "asker-7")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.clientProfile").doesNotExist());
    mvc.perform(get("/addons/host/context?subject=self").header("Authorization", token("records", CONSULTANT, 10L, 42L, "asker-7")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.clientProfile").doesNotExist());
    mvc.perform(get("/addons/host/context").header("Authorization", token("records", CONSULTANT, 10L, null, null)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.clientProfile").doesNotExist());
    mvc.perform(get("/addons/host/context").header("Authorization", token("records", ASKER, 10L, 42L, null)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.clientProfile").doesNotExist());
    assertThat(CORE.clientProfileRequests.get()).isEqualTo(before);
  }

  @Test
  void passesAClientTheRegistrationDataOfTheirOwnSessionsWhenTheAddonAsksForIt() throws Exception {
    mvc.perform(get("/addons/host/context").header("Authorization", token("records", ASKER, null, null, null)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.registration.length()").value(2))
        .andExpect(jsonPath("$.registration[0].postcode").value("80331"))
        .andExpect(jsonPath("$.registration[0].gender").value("female"))
        .andExpect(jsonPath("$.registration[0].userAge").value(34))
        .andExpect(jsonPath("$.clientProfile").doesNotExist());
    assertThat(CORE.lastRegistrationRequest.get("uri"))
        .isEqualTo("/users/addon-context/registration?userId=asker-7&tenantId=1");
    // Within an agency only the sessions of that agency.
    mvc.perform(get("/addons/host/context").header("Authorization", token("records", ASKER, 20L, null, null)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.registration.length()").value(1))
        .andExpect(jsonPath("$.registration[0].sessionId").value(51));
  }

  @Test
  void passesNoRegistrationDataWithoutOptInOrToACounsellor() throws Exception {
    int before = CORE.registrationRequests.get();
    mvc.perform(get("/addons/host/context").header("Authorization", token(ASKER, null, null, null)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.registration").doesNotExist());
    mvc.perform(get("/addons/host/context").header("Authorization", token("records", CONSULTANT, 10L, null, null)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.registration").doesNotExist());
    mvc.perform(get("/addons/host/context").header("Authorization", token("records", CONSULTANT, 10L, 42L, "asker-7")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.registration").doesNotExist());
    assertThat(CORE.registrationRequests.get()).isEqualTo(before);
  }

  @Test
  void answersAClientsContextWithoutRegistrationWhenUserServiceHasNone() throws Exception {
    CORE.registrationStatus = 404;
    mvc.perform(get("/addons/host/context").header("Authorization", token("records", new Caller("asker-8", "client8", Set.of("user"), 1L, "keycloak-token"), null, null, null)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessions.length()").value(4))
        .andExpect(jsonPath("$.registration").doesNotExist());
  }

  @Test
  void answersTheContextWithoutProfileWhenUserServiceHasNone() throws Exception {
    for (int status : new int[] {404, 500}) {
      CORE.clientProfileStatus = status;
      mvc.perform(get("/addons/host/context").header("Authorization", token("records", CONSULTANT, 10L, 42L, "asker-7")))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.sessions.length()").value(3))
          .andExpect(jsonPath("$.clientProfile").doesNotExist());
    }
  }

  @Test
  void answersTheDpaGateOfTheTokensTraegerAndCachesIt() throws Exception {
    int before = CORE.gateRequests.get();
    for (int i = 0; i < 2; i++) {
      mvc.perform(get("/addons/host/gates").header("Authorization", token(ASKER, null, null, null)))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.dpa.status").value("OUTDATED"))
          .andExpect(jsonPath("$.dpa.newCounsellingAllowed").value(false))
          .andExpect(jsonPath("$.dpa.signed").value(false))
          .andExpect(jsonPath("$.dpa.dpaPublished").doesNotExist());
    }
    assertThat(CORE.gateRequests.get() - before).isEqualTo(1);
    assertThat(CORE.lastGateRequest.get("uri")).isEqualTo("/tenantadmin/1/dpa/gate");
    assertThat(CORE.lastGateRequest.get("authorization")).isEqualTo("Bearer service-token");
  }

  @Test
  void answersTheContextOfTheClientWithinTheTokensAgency() throws Exception {
    mvc.perform(get("/addons/host/context").header("Authorization", token(CONSULTANT, 10L, 42L, "asker-7")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.userId").value("asker-7"))
        .andExpect(jsonPath("$.agencyIds.length()").value(1))
        .andExpect(jsonPath("$.sessions.length()").value(3))
        .andExpect(jsonPath("$.consultants.length()").value(2));
    assertThat(CORE.lastContextRequest.get("uri")).isEqualTo("/users/addon-context?userId=asker-7&tenantId=1");
    assertThat(CORE.lastContextRequest.get("authorization")).isEqualTo("Bearer service-token");

    mvc.perform(get("/addons/host/context?subject=self").header("Authorization", token(ASKER, null, null, null)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessions.length()").value(4));
    assertThat(CORE.lastContextRequest.get("uri")).isEqualTo("/users/addon-context?userId=asker-7&tenantId=1");

    mvc.perform(get("/addons/host/context?subject=asker").header("Authorization", token(ASKER, null, null, null)))
        .andExpect(status().isForbidden());
    mvc.perform(get("/addons/host/context?subject=boss").header("Authorization", token(ASKER, null, null, null)))
        .andExpect(status().isBadRequest());

    CORE.contextStatus = 404;
    mvc.perform(get("/addons/host/context").header("Authorization", token(ASKER, null, null, null)))
        .andExpect(status().isNotFound());
    CORE.contextStatus = 500;
    mvc.perform(get("/addons/host/context").header("Authorization", token(ASKER, null, null, null)))
        .andExpect(status().isBadGateway());
  }

  private static String counsellorNotification(String slot) {
    return """
        { "recipient": "counsellors", "appId": "case-panel", "important": false,
          "title": { "de": "Antworten geteilt" },
          "text": { "de": "Ihr Klient hat seine Antworten geteilt." },
          "target": { "slot": "%s" } }
        """
        .formatted(slot);
  }

  @Test
  void notifiesTheCounsellorsOfTheClientInTheirOwnSession() throws Exception {
    mvc.perform(
            post("/addons/host/notifications")
                .header("Authorization", token(ASKER, 10L, null, null))
                .contentType(MediaType.APPLICATION_JSON)
                .content(counsellorNotification("consultant.session")))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.ids.length()").value(2));

    assertThat(CORE.notifications).hasSize(2);
    var first = json.readTree(CORE.notifications.get(0));
    var second = json.readTree(CORE.notifications.get(1));
    assertThat(first.get("userId").asString()).isEqualTo("consultant-1");
    assertThat(first.get("sessionId").asLong()).isEqualTo(42);
    assertThat(second.get("userId").asString()).isEqualTo("consultant-2");
    assertThat(second.get("sessionId").asLong()).isEqualTo(43);
  }

  @Test
  void aCounsellorInASessionNotifiesOnlyTheOtherCounsellorsOfThatSession() throws Exception {
    mvc.perform(
            post("/addons/host/notifications")
                .header("Authorization", token(CONSULTANT, 10L, 42L, "asker-7"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(counsellorNotification("consultant.session")))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.ids.length()").value(0));
    assertThat(CORE.notifications).isEmpty();
  }

  @Test
  void refusesCounsellorNotificationsWithoutAClientOrToASlotCounsellorsCannotOpen() throws Exception {
    mvc.perform(
            post("/addons/host/notifications")
                .header("Authorization", token(CONSULTANT, 10L, null, null))
                .contentType(MediaType.APPLICATION_JSON)
                .content(counsellorNotification("consultant.session")))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/addons/host/notifications")
                .header("Authorization", token(ASKER, null, null, null))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    { "recipient": "counsellors", "appId": "client-page",
                      "title": { "de": "x" }, "text": { "de": "y" }, "target": { "slot": "asker.navigation" } }
                    """))
        .andExpect(status().isBadRequest());
    assertThat(CORE.notifications).isEmpty();
  }

  @Test
  void aClientsSessionHeaderMustNameOneOfTheirOwnSessions() throws Exception {
    enablement.setGlobal("demo", true, "test");
    enablement.setForTenant("demo", 1L, true, "test");
    var client =
        org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt()
            .jwt(j -> j.subject("asker-7").claim("tenantId", 1).claim("realm_access", java.util.Map.of("roles", java.util.List.of("user"))));

    mvc.perform(get("/addons/demo/api/echo").with(client).header("X-Oriso-Session-Id", "42"))
        .andExpect(status().isCreated());
    assertThat(CORE.lastContextRequest.get("uri")).contains("userId=asker-7").contains("tenantId=1");
    var token =
        issuer.decoder().decode(ADDON.lastRequest.get("header:authorization").substring("Bearer ".length()));
    assertThat(((Number) token.getClaim("sessionId")).longValue()).isEqualTo(42L);
    assertThat(((Number) token.getClaim("agencyId")).longValue()).isEqualTo(10L);
    assertThat(token.getClaims()).doesNotContainKey("askerId");

    mvc.perform(get("/addons/registry").with(client).header("X-Oriso-Session-Id", "42"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.addons[0].apps[0].slots[1]").value("asker.session-menu"));

    mvc.perform(get("/addons/demo/api/echo").with(client).header("X-Oriso-Session-Id", "99"))
        .andExpect(status().isForbidden());
    mvc.perform(get("/addons/registry").with(client).header("X-Oriso-Session-Id", "99"))
        .andExpect(status().isForbidden());

    CORE.contextStatus = 404;
    mvc.perform(get("/addons/demo/api/echo").with(client).header("X-Oriso-Session-Id", "42"))
        .andExpect(status().isForbidden());
  }
}
