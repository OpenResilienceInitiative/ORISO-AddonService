package org.oriso.addonservice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.oriso.addonservice.discovery.AddonDiscovery;
import org.oriso.addonservice.enablement.AddonEnablementRepository;
import org.oriso.addonservice.enablement.EnablementService;
import org.oriso.addonservice.security.AgencyMembership;
import org.oriso.addonservice.security.Caller;
import org.oriso.addonservice.security.ChatAccess;
import org.oriso.addonservice.security.SessionAccess;
import org.oriso.addonservice.token.AddonTokenIssuer;
import org.oriso.addonservice.token.TechnicalClientToken;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Add-ons in a counsellor group chat (Interna/team chat): the {@code X-Oriso-Chat-Id} context. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ChatContextIntegrationTest {

  private static final String MANIFEST =
      """
      {
        "name": "%s", "version": "1.0.0", "contract": "oriso-addon/v1", "react": "^19",
        "ui": "/ui/entry.js",
        "apps": [
          { "id": "board", "title": { "de": "Teamboard" },
            "slots": ["consultant.navigation", "consultant.chat", "consultant.chat-menu"] },
          { "id": "case-panel", "title": { "de": "Fall" }, "slots": ["consultant.session"] }
        ]
      }
      """;

  private static final FakeAddon ADDON = start("team");
  private static final FakeCore CORE = startCore();

  @Autowired MockMvc mvc;
  @Autowired AddonDiscovery discovery;
  @Autowired EnablementService enablement;
  @Autowired AddonEnablementRepository repository;
  @Autowired AddonTokenIssuer issuer;
  @Autowired TechnicalClientToken technicalToken;
  @Autowired JsonMapper json;
  @MockitoBean AgencyMembership membership;
  @MockitoBean SessionAccess sessions;
  @MockitoBean ChatAccess chats;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("addons.discovery.static-addons", () -> ADDON.baseUrl().toString());
    registry.add("addons.user-service.base-url", () -> CORE.baseUrl().toString());
    registry.add("addons.technical-client.token-url", () -> CORE.baseUrl() + "/token");
    registry.add("addons.technical-client.client-secret", () -> "secret");
  }

  @AfterAll
  static void stop() {
    ADDON.close();
    CORE.close();
  }

  @BeforeEach
  void setUp() {
    repository.deleteAll();
    enablement.setGlobal("team", true, "test");
    enablement.setForTenant("team", 1L, true, "test");
    discovery.refresh();
    technicalToken.invalidate();
    CORE.lastNotification.clear();
    CORE.notificationStatus = 201;
  }

  private static JwtRequestPostProcessor user(String... roles) {
    return jwt().jwt(
            j ->
                j.subject("consultant-1")
                    .claim("tenantId", 1L)
                    .claim("realm_access", Map.of("roles", List.of(roles))));
  }

  private void chat(long chatId, Long... agencies) {
    when(chats.find(any(), eq(chatId))).thenReturn(Optional.of(new ChatAccess.ChatInfo(Set.of(agencies))));
  }

  @Test
  void aChatListsOnlyAppsWithAChatSlotAndOnlyTheirChatSlots() throws Exception {
    chat(7L, 10L);

    mvc.perform(get("/addons/registry").with(user("consultant")).header("X-Oriso-Chat-Id", "7"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.addons[0].name").value("team"))
        .andExpect(jsonPath("$.addons[0].apps.length()").value(1))
        .andExpect(jsonPath("$.addons[0].apps[0].id").value("board"))
        .andExpect(jsonPath("$.addons[0].apps[0].slots.length()").value(2))
        .andExpect(jsonPath("$.addons[0].apps[0].slots[0]").value("consultant.chat"))
        .andExpect(jsonPath("$.addons[0].apps[0].slots[1]").value("consultant.chat-menu"));
    verify(membership, never()).requireAgenciesOf(any());
    verify(sessions, never()).find(any(), anyLong());
  }

  @Test
  void theChatsAgenciesDecideEnablement() throws Exception {
    enablement.setForAgency("team", 1L, 10L, false, "test");
    chat(7L, 10L);
    chat(8L, 10L, 11L);

    mvc.perform(get("/addons/registry").with(user("consultant")).header("X-Oriso-Chat-Id", "7"))
        .andExpect(jsonPath("$.addons").isEmpty());
    mvc.perform(get("/addons/registry").with(user("consultant")).header("X-Oriso-Chat-Id", "8"))
        .andExpect(jsonPath("$.addons[0].name").value("team"));
    mvc.perform(get("/addons/team/api/echo").with(user("consultant")).header("X-Oriso-Chat-Id", "7"))
        .andExpect(status().isForbidden());
    mvc.perform(get("/addons/team/api/echo").with(user("consultant")).header("X-Oriso-Chat-Id", "8"))
        .andExpect(status().is2xxSuccessful());
  }

  @Test
  void aChatWithoutAgenciesFollowsTheTragerSwitch() throws Exception {
    chat(9L);

    mvc.perform(get("/addons/registry").with(user("consultant")).header("X-Oriso-Chat-Id", "9"))
        .andExpect(jsonPath("$.addons[0].name").value("team"));

    enablement.setForTenant("team", 1L, false, "test");
    mvc.perform(get("/addons/registry").with(user("consultant")).header("X-Oriso-Chat-Id", "9"))
        .andExpect(jsonPath("$.addons").isEmpty());
    mvc.perform(get("/addons/team/api/echo").with(user("consultant")).header("X-Oriso-Chat-Id", "9"))
        .andExpect(status().isForbidden());
  }

  @Test
  void theGatewayPassesTheChatInTheTokenWithoutSessionOrClient() throws Exception {
    chat(7L, 10L);
    chat(8L, 10L, 11L);

    mvc.perform(get("/addons/team/api/echo").with(user("consultant")).header("X-Oriso-Chat-Id", "7"))
        .andExpect(status().is2xxSuccessful());
    Jwt token = decode(ADDON.lastRequest.get("header:authorization"));
    assertThat(((Number) token.getClaim("chatId")).longValue()).isEqualTo(7L);
    assertThat(((Number) token.getClaim("agencyId")).longValue()).isEqualTo(10L);
    assertThat(token.hasClaim("sessionId")).isFalse();
    assertThat(token.hasClaim("askerId")).isFalse();

    mvc.perform(get("/addons/team/api/echo").with(user("consultant")).header("X-Oriso-Chat-Id", "8"))
        .andExpect(status().is2xxSuccessful());
    token = decode(ADDON.lastRequest.get("header:authorization"));
    assertThat(((Number) token.getClaim("chatId")).longValue()).isEqualTo(8L);
    assertThat(token.hasClaim("agencyId")).isFalse();
  }

  @Test
  void nonMembersAndOtherRolesAreRefused() throws Exception {
    when(chats.find(any(), eq(7L))).thenReturn(Optional.empty());
    mvc.perform(get("/addons/registry").with(user("consultant")).header("X-Oriso-Chat-Id", "7"))
        .andExpect(status().isForbidden());
    mvc.perform(get("/addons/team/api/echo").with(user("consultant")).header("X-Oriso-Chat-Id", "7"))
        .andExpect(status().isForbidden());

    chat(8L, 10L);
    mvc.perform(get("/addons/registry").with(user("user")).header("X-Oriso-Chat-Id", "8"))
        .andExpect(status().isForbidden());
    mvc.perform(get("/addons/registry").with(user("consultant")).header("X-Oriso-Chat-Id", "abc"))
        .andExpect(status().isBadRequest());
  }

  @Test
  void aChatAndASessionCannotBeCombinedAndASessionHeaderIsNeverAChat() throws Exception {
    chat(7L, 10L);
    mvc.perform(
            get("/addons/registry")
                .with(user("consultant"))
                .header("X-Oriso-Chat-Id", "7")
                .header("X-Oriso-Session-Id", "7"))
        .andExpect(status().isBadRequest());

    mvc.perform(get("/addons/registry").with(user("consultant")).header("X-Oriso-Session-Id", "7"))
        .andExpect(status().isForbidden());
    verify(chats, never()).find(any(), anyLong());
  }

  @Test
  void chatSlotsNeedAChatInTheTokenForNotifications() throws Exception {
    var counsellor = new Caller("consultant-1", "jane", Set.of("consultant"), 1L, "keycloak-token");

    notify(issuer.issue("team", counsellor, 10L, null, null, 7L), "self", "consultant.chat-menu")
        .andExpect(status().isAccepted());
    JsonNode sent = json.readTree(CORE.lastNotification.get("body"));
    assertThat(sent.get("userId").asString()).isEqualTo("consultant-1");
    assertThat(sent.get("slot").asString()).isEqualTo("consultant.chat-menu");
    assertThat(sent.get("chatId").asLong()).isEqualTo(7L);
    assertThat(sent.get("sessionId").isNull()).isTrue();

    notify(issuer.issue("team", counsellor, 10L), "self", "consultant.chat").andExpect(status().isBadRequest());
    notify(issuer.issue("team", counsellor, 10L, null, null, 7L), "counsellors", "consultant.chat")
        .andExpect(status().isBadRequest());

    notify(issuer.issue("team", counsellor, 10L), "self", "consultant.navigation").andExpect(status().isAccepted());
    assertThat(json.readTree(CORE.lastNotification.get("body")).has("chatId")).isFalse();
  }

  private org.springframework.test.web.servlet.ResultActions notify(String token, String recipient, String slot)
      throws Exception {
    return mvc.perform(
        post("/addons/host/notifications")
            .header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .content(
                """
                { "recipient": "%s", "appId": "board",
                  "title": { "de": "Neu im Team" }, "text": { "de": "Ein Eintrag wartet" },
                  "target": { "slot": "%s" } }
                """
                    .formatted(recipient, slot)));
  }

  private Jwt decode(String authorization) throws Exception {
    RSAKey key = (RSAKey) JWKSet.parse(issuer.publicJwks()).getKeys().getFirst();
    return NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey())
        .build()
        .decode(authorization.substring("Bearer ".length()));
  }

  private static FakeAddon start(String name) {
    try {
      return new FakeAddon(name, MANIFEST);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static FakeCore startCore() {
    try {
      return new FakeCore();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
