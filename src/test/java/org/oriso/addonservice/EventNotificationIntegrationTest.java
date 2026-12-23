package org.oriso.addonservice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.oriso.addonservice.discovery.AddonDiscovery;
import org.oriso.addonservice.lifecycle.EventDelivery;
import org.oriso.addonservice.lifecycle.EventDeliveryRepository;
import org.oriso.addonservice.security.Caller;
import org.oriso.addonservice.token.AddonTokenIssuer;
import org.oriso.addonservice.token.TechnicalClientToken;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.json.JsonMapper;

/** Host API: an add-on notifies the counsellor of a lifecycle event with that event's token. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EventNotificationIntegrationTest {

  private static final FakeAddon ADDON = start(() -> new FakeAddon());
  private static final FakeCore CORE = start(FakeCore::new);

  @Autowired MockMvc mvc;
  @Autowired AddonDiscovery discovery;
  @Autowired AddonTokenIssuer issuer;
  @Autowired TechnicalClientToken technicalToken;
  @Autowired EventDeliveryRepository deliveries;
  @Autowired JsonMapper json;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("addons.discovery.static-addons", () -> ADDON.baseUrl().toString());
    registry.add("addons.user-service.base-url", () -> CORE.baseUrl().toString());
    registry.add("addons.user-service.context-cache-ttl", () -> "0s");
    registry.add("addons.technical-client.token-url", () -> CORE.baseUrl() + "/token");
    registry.add("addons.technical-client.client-secret", () -> "secret");
  }

  @AfterAll
  static void stop() {
    ADDON.close();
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

  private static final String CONSULTANT_CONTEXT =
      """
      { "userId": "consultant-1", "type": "consultant", "agencyIds": [10],
        "sessions": [
          { "id": 42, "agencyId": 10, "consultantId": "consultant-1", "status": "IN_PROGRESS" },
          { "id": 51, "agencyId": 20, "consultantId": "consultant-1", "status": "IN_PROGRESS" } ],
        "consultants": [ { "id": "consultant-1", "username": "jane", "displayName": "Jane D" } ] }
      """;

  private static final String NOTIFICATION =
      """
      { "recipient": "event-consultant", "appId": "case-panel", "important": true,
        "title": { "de": "Termin dokumentieren" },
        "text": { "de": "Der Termin ist vorbei. Hat er stattgefunden?" },
        "target": { "slot": "consultant.session" } }
      """;

  @BeforeEach
  void setUp() {
    discovery.refresh();
    technicalToken.invalidate();
    deliveries.deleteAll();
    CORE.notifications.clear();
    CORE.notificationStatus = 201;
    CORE.contextStatus = 200;
    CORE.contextBody = CONSULTANT_CONTEXT;
  }

  private String eventToken(String eventId, long sessionId, Long agencyId) {
    deliveries.save(
        new EventDelivery(eventId, "session.interaction", "demo", 1L, "{}", Instant.now()));
    return issuer.issueForEvent(
        "demo", 1L, new AddonTokenIssuer.EventScope(eventId, sessionId, agencyId, "consultant-1"));
  }

  private ResultActions notify(String token, String body) throws Exception {
    return mvc.perform(
        post("/addons/host/notifications")
            .header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body));
  }

  @Test
  void notifiesTheCounsellorOfTheEventInItsSession() throws Exception {
    notify(eventToken("ev-1", 42, 10L), NOTIFICATION)
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.id").value("n-1"));

    assertThat(CORE.lastContextRequest.get("uri")).isEqualTo("/users/addon-context?userId=consultant-1&tenantId=1");
    assertThat(CORE.notifications).singleElement().satisfies(body -> {
      var sent = json.readTree(body);
      assertThat(sent.get("userId").asString()).isEqualTo("consultant-1");
      assertThat(sent.get("tenantId").asLong()).isEqualTo(1L);
      assertThat(sent.get("addon").asString()).isEqualTo("demo");
      assertThat(sent.get("appId").asString()).isEqualTo("case-panel");
      assertThat(sent.get("slot").asString()).isEqualTo("consultant.session");
      assertThat(sent.get("sessionId").asLong()).isEqualTo(42L);
      assertThat(sent.get("important").asBoolean()).isTrue();
    });
    assertThat(deliveries.findByEventId("ev-1").getFirst().getNotifiedAt()).isNotNull();
  }

  @Test
  void passesTheActionButtonsOnAndChecksThemBeforeClaimingTheEvent() throws Exception {
    String token = eventToken("ev-actions", 42, 10L);
    String actions =
        """
        , "actions": [ { "label": { "de": "Hat stattgefunden" },
          "target": { "appId": "%s", "slot": "consultant.session", "params": { "outcome": "held" } } } ] }
        """;
    String body = NOTIFICATION.substring(0, NOTIFICATION.lastIndexOf('}'));

    notify(token, body + actions.formatted("unknown")).andExpect(status().is4xxClientError());
    assertThat(CORE.notifications).isEmpty();

    notify(token, body + actions.formatted("case-panel")).andExpect(status().isAccepted());
    assertThat(CORE.notifications).singleElement().satisfies(sent -> {
      var action = json.readTree(sent).get("actions").get(0);
      assertThat(action.get("label").get("de").asString()).isEqualTo("Hat stattgefunden");
      assertThat(action.get("target").get("params").get("outcome").asString()).isEqualTo("held");
    });
  }

  @Test
  void notifiesAtMostOncePerEvent() throws Exception {
    String token = eventToken("ev-2", 42, 10L);
    notify(token, NOTIFICATION).andExpect(status().isAccepted());

    var row = deliveries.findByEventId("ev-2").getFirst();
    deliveries.save(row);
    notify(token, NOTIFICATION).andExpect(status().isConflict());
    String again = issuer.issueForEvent("demo", 1L, new AddonTokenIssuer.EventScope("ev-2", 42, 10L, "consultant-1"));
    notify(again, NOTIFICATION).andExpect(status().isConflict());

    assertThat(CORE.notifications).hasSize(1);
  }

  @Test
  void anEventCanBeNotifiedAgainWhenUserServiceFailed() throws Exception {
    String token = eventToken("ev-3", 42, 10L);
    CORE.notificationStatus = 500;
    notify(token, NOTIFICATION).andExpect(status().isBadGateway());
    assertThat(deliveries.findByEventId("ev-3").getFirst().getNotifiedAt()).isNull();

    CORE.notificationStatus = 201;
    notify(token, NOTIFICATION).andExpect(status().isAccepted());
    assertThat(CORE.notifications).hasSize(2);
  }

  @Test
  void refusesACounsellorNoLongerAssignedToTheSession() throws Exception {
    notify(eventToken("ev-4", 77, 10L), NOTIFICATION).andExpect(status().isUnprocessableContent());
    notify(eventToken("ev-5", 51, 10L), NOTIFICATION).andExpect(status().isUnprocessableContent());

    CORE.contextStatus = 404;
    notify(eventToken("ev-6", 42, 10L), NOTIFICATION).andExpect(status().isUnprocessableContent());

    CORE.contextStatus = 200;
    CORE.contextBody = CONSULTANT_CONTEXT.replace("\"type\": \"consultant\"", "\"type\": \"asker\"");
    notify(eventToken("ev-7", 42, 10L), NOTIFICATION).andExpect(status().isUnprocessableContent());

    assertThat(CORE.notifications).isEmpty();
    assertThat(deliveries.findAll()).allSatisfy(row -> assertThat(row.getNotifiedAt()).isNull());
  }

  @Test
  void onlyTheTokenOfAnEventCanNotifyItsCounsellor() throws Exception {
    var consultant = new Caller("consultant-1", "jane", Set.of("consultant"), 1L, "keycloak-token");
    notify(issuer.issue("demo", consultant, 10L, 42L, "asker-7"), NOTIFICATION).andExpect(status().isForbidden());
    notify(issuer.issueForService("demo", 1L), NOTIFICATION).andExpect(status().isForbidden());

    String eventToken = eventToken("ev-8", 42, 10L);
    notify(eventToken, NOTIFICATION.replace("event-consultant", "self")).andExpect(status().isForbidden());
    notify(eventToken, NOTIFICATION.replace("event-consultant", "counsellors")).andExpect(status().isForbidden());
    notify(eventToken, NOTIFICATION.replace("case-panel", "client-page").replace("consultant.session", "asker.navigation"))
        .andExpect(status().isBadRequest());

    assertThat(CORE.notifications).isEmpty();
    assertThat(deliveries.findByEventId("ev-8").getFirst().getNotifiedAt()).isNull();
  }
}
