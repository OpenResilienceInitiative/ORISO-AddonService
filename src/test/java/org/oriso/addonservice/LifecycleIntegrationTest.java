package org.oriso.addonservice;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.oriso.addonservice.discovery.AddonDiscovery;
import org.oriso.addonservice.lifecycle.EventDeliveryRepository;
import org.oriso.addonservice.lifecycle.EventDispatcher;
import org.oriso.addonservice.lifecycle.LifecycleEvents;
import org.oriso.addonservice.token.AddonTokenIssuer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.security.oauth2.jwt.Jwt;

/** Lifecycle events: queued per subscribed add-on, delivered with a service token, retried. */
@SpringBootTest
@ActiveProfiles("test")
class LifecycleIntegrationTest {

  private static final FakeAddon ADDON = start(() -> new FakeAddon());
  private static final FakeAddon FINDER = start(() -> new FakeAddon("finder", FakeAddon.AGENCY_FINDER_MANIFEST));
  /** Starts at real time: the add-on side validates the service token against the real clock. */
  private static final Instant START = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
  private static final MutableClock CLOCK = new MutableClock(START);

  @Autowired AddonDiscovery discovery;
  @Autowired LifecycleEvents events;
  @Autowired EventDispatcher dispatcher;
  @Autowired EventDeliveryRepository deliveries;
  @Autowired AddonTokenIssuer issuer;
  @Autowired tools.jackson.databind.json.JsonMapper json;

  @TestConfiguration
  static class Clocks {
    @Bean
    @Primary
    java.time.Clock testClock() {
      return CLOCK;
    }
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("addons.discovery.static-addons", () -> ADDON.baseUrl() + "," + FINDER.baseUrl());
    registry.add("spring.main.allow-bean-definition-overriding", () -> "true");
  }

  @AfterAll
  static void stop() {
    ADDON.close();
    FINDER.close();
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

  @BeforeEach
  void setUp() {
    deliveries.deleteAll();
    discovery.refresh();
    ADDON.events.clear();
    FINDER.events.clear();
    ADDON.eventStatus = 204;
    CLOCK.set(START);
  }

  private static final String USER_DELETED =
      """
      {"id":"ev-1","type":"user.deleted","occurredAt":"2026-11-13T09:59:00Z","tenantId":1,"userId":"asker-7","role":"asker"}
      """;

  @Test
  void deliversASubscribedEventOnceWithAServiceToken() throws Exception {
    assertThat(events.accept(USER_DELETED)).isEqualTo(1);
    assertThat(events.accept(USER_DELETED)).isZero();

    assertThat(dispatcher.dispatch()).isEqualTo(1);
    assertThat(ADDON.events).singleElement().satisfies(request -> {
      assertThat(request.get("method")).isEqualTo("POST");
      assertThat(request.get("body")).contains("\"userId\":\"asker-7\"");
      Jwt jwt = issuer.decoder().decode(request.get("authorization").substring("Bearer ".length()));
      assertThat(jwt.getAudience()).containsExactly("demo");
      assertThat(jwt.getClaimAsStringList("roles")).containsExactly(AddonTokenIssuer.SERVICE_ROLE);
      assertThat(((Number) jwt.getClaim("tenantId")).longValue()).isEqualTo(1L);
      assertThat(jwt.getClaims()).doesNotContainKeys("eventId", "sessionId", "consultantId");
    });
    assertThat(deliveries.findByEventId("ev-1")).singleElement().satisfies(row -> {
      assertThat(row.getDeliveredAt()).isNotNull();
      assertThat(row.getAttempts()).isEqualTo(1);
    });
    assertThat(dispatcher.dispatch()).isZero();
  }

  @Test
  void ignoresUnsubscribedUnknownAndMalformedEvents() {
    assertThat(events.accept("{\"id\":\"ev-2\",\"type\":\"session.deleted\",\"tenantId\":1,\"sessionId\":4}")).isZero();
    assertThat(events.accept("{\"id\":\"ev-3\",\"type\":\"tenant.renamed\"}")).isZero();
    assertThat(events.accept("{\"type\":\"user.deleted\"}")).isZero();
    assertThat(events.accept("not json")).isZero();
    assertThat(deliveries.count()).isZero();
  }

  @Test
  void retriesWithGrowingPausesAndGivesUpAfterTheLimit() {
    ADDON.eventStatus = 500;
    events.accept(USER_DELETED);

    dispatcher.dispatch();
    var row = deliveries.findByEventId("ev-1").getFirst();
    assertThat(row.getDeliveredAt()).isNull();
    assertThat(row.getLastError()).isEqualTo("HTTP 500");
    assertThat(row.getNextAttemptAt()).isEqualTo(START.plusSeconds(30));
    assertThat(dispatcher.dispatch()).isZero();

    CLOCK.advance(Duration.ofSeconds(30));
    ADDON.eventStatus = 204;
    assertThat(dispatcher.dispatch()).isEqualTo(1);
    assertThat(deliveries.findByEventId("ev-1").getFirst().getDeliveredAt()).isNotNull();

    deliveries.deleteAll();
    ADDON.eventStatus = 503;
    events.accept(USER_DELETED.replace("ev-1", "ev-9"));
    CLOCK.advance(Duration.ofDays(8));
    dispatcher.dispatch();
    var failed = deliveries.findByEventId("ev-9").getFirst();
    assertThat(failed.getFailedAt()).isNotNull();
    CLOCK.advance(Duration.ofDays(1));
    assertThat(dispatcher.dispatch()).isZero();
  }

  @Test
  void forwardsUserRegisteredWithOnlyTheContractFields() throws Exception {
    String registered =
        """
        {"id":"ev-r","type":"user.registered","occurredAt":"2026-11-17T10:00:00Z","tenantId":1,
         "userId":"asker-9","registrationRef":"ref-123","email":"a@b.de","username":"secret"}
        """;
    assertThat(events.accept(registered)).isEqualTo(1);
    assertThat(dispatcher.dispatch()).isEqualTo(1);
    assertThat(ADDON.events).isEmpty();
    assertThat(FINDER.events).singleElement().satisfies(request -> {
      assertThat(json.readTree(request.get("body")))
          .isEqualTo(
              json.readTree(
                  """
                  {"id":"ev-r","type":"user.registered","occurredAt":"2026-11-17T10:00:00Z","tenantId":1,
                   "userId":"asker-9","registrationRef":"ref-123"}
                  """));
      Jwt jwt = issuer.decoder().decode(request.get("authorization").substring("Bearer ".length()));
      assertThat(jwt.getAudience()).containsExactly("finder");
      assertThat(jwt.getClaimAsStringList("roles")).containsExactly(AddonTokenIssuer.SERVICE_ROLE);
    });

    assertThat(events.accept("{\"id\":\"ev-r2\",\"type\":\"user.registered\",\"tenantId\":1}")).isZero();
  }

  @Test
  void forwardsSessionInteractionsWithoutContent() throws Exception {
    String interaction =
        """
        {"id":"ev-i","type":"session.interaction","occurredAt":"2026-11-17T10:00:00Z","tenantId":1,
         "sessionId":16,"agencyId":10,"consultantId":"consultant-1","interactionType":"video_call","message":"Hallo"}
        """;
    assertThat(events.accept(interaction)).isEqualTo(1);
    assertThat(dispatcher.dispatch()).isEqualTo(1);
    assertThat(FINDER.events).singleElement().satisfies(request -> {
      assertThat(json.readTree(request.get("body")))
          .isEqualTo(
              json.readTree(
                  """
                  {"id":"ev-i","type":"session.interaction","occurredAt":"2026-11-17T10:00:00Z","tenantId":1,
                   "sessionId":16,"agencyId":10,"consultantId":"consultant-1","interactionType":"video_call"}
                  """));
      Jwt jwt = issuer.decoder().decode(request.get("authorization").substring("Bearer ".length()));
      assertThat(jwt.getClaimAsStringList("roles")).containsExactly(AddonTokenIssuer.SERVICE_ROLE);
      assertThat(jwt.getClaimAsString("eventId")).isEqualTo("ev-i");
      assertThat(((Number) jwt.getClaim("sessionId")).longValue()).isEqualTo(16L);
      assertThat(((Number) jwt.getClaim("agencyId")).longValue()).isEqualTo(10L);
      assertThat(jwt.getClaimAsString("consultantId")).isEqualTo("consultant-1");
      assertThat(jwt.getClaims()).doesNotContainKey("askerId");
    });

    FINDER.events.clear();
    assertThat(events.accept(interaction.replace("ev-i", "ev-n").replace("\"consultantId\":\"consultant-1\",", ""))).isEqualTo(1);
    assertThat(dispatcher.dispatch()).isEqualTo(1);
    assertThat(FINDER.events).singleElement().satisfies(request -> {
      Jwt jwt = issuer.decoder().decode(request.get("authorization").substring("Bearer ".length()));
      assertThat(jwt.getClaims()).doesNotContainKeys("eventId", "sessionId", "consultantId");
    });

    assertThat(events.accept(interaction.replace("ev-i", "ev-j").replace("video_call", "chat"))).isZero();
    assertThat(events.accept(interaction.replace("ev-i", "ev-k").replace("\"sessionId\":16,", ""))).isZero();
  }

  @Test
  void forwardsTheDurationAndKindOfAnAppointmentOnly() throws Exception {
    String appointment =
        """
        {"id":"ev-a","type":"session.interaction","occurredAt":"2026-11-17T10:00:00Z","tenantId":1,
         "sessionId":16,"agencyId":10,"consultantId":"consultant-1","interactionType":"appointment",
         "durationMinutes":50,"appointmentKind":"onsite"}
        """;
    assertThat(events.accept(appointment)).isEqualTo(1);
    assertThat(events.accept(appointment.replace("ev-a", "ev-b").replace("50", "1441").replace("onsite", "fax"))).isEqualTo(1);
    assertThat(events.accept(appointment.replace("ev-a", "ev-c").replace("50", "\"50\"").replace("onsite", "chat"))).isEqualTo(1);
    assertThat(events.accept(appointment.replace("ev-a", "ev-d").replace("50", "0").replace("onsite", "video"))).isEqualTo(1);
    assertThat(events.accept(appointment.replace("ev-a", "ev-e").replace("\"appointment\"", "\"message\""))).isEqualTo(1);
    assertThat(dispatcher.dispatch()).isEqualTo(5);

    var bodies = FINDER.events.stream().map(request -> json.readTree(request.get("body"))).toList();
    String base =
        """
        "id":"%s","type":"session.interaction","occurredAt":"2026-11-17T10:00:00Z","tenantId":1,
        "sessionId":16,"agencyId":10,"consultantId":"consultant-1","interactionType":"%s"
        """;
    assertThat(bodies)
        .containsExactlyInAnyOrder(
            json.readTree("{" + base.formatted("ev-a", "appointment") + ",\"durationMinutes\":50,\"appointmentKind\":\"onsite\"}"),
            json.readTree("{" + base.formatted("ev-b", "appointment") + "}"),
            json.readTree("{" + base.formatted("ev-c", "appointment") + ",\"appointmentKind\":\"chat\"}"),
            json.readTree("{" + base.formatted("ev-d", "appointment") + ",\"appointmentKind\":\"video\"}"),
            json.readTree("{" + base.formatted("ev-e", "message") + "}"));
  }

  /** A clock the test moves. */
  static final class MutableClock extends java.time.Clock {
    private volatile Instant now;

    MutableClock(Instant now) {
      this.now = now;
    }

    void set(Instant instant) {
      now = instant;
    }

    void advance(Duration duration) {
      now = now.plus(duration);
    }

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public java.time.Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }
}
