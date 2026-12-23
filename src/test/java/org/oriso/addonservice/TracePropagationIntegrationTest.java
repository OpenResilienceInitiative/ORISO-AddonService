package org.oriso.addonservice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.oriso.addonservice.discovery.AddonDiscovery;
import org.oriso.addonservice.enablement.EnablementService;
import org.oriso.addonservice.security.AgencyMembership;
import org.oriso.addonservice.security.Caller;
import org.oriso.addonservice.token.AddonTokenIssuer;
import org.oriso.addonservice.token.TechnicalClientToken;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Trace context reaches the platform services the AddonService calls (TenantService, Keycloak), so
 * one request is one trace in SigNoz, but never an add-on: add-ons may be run by third parties.
 */
@SpringBootTest(properties = "management.tracing.sampling.probability=1.0")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class TracePropagationIntegrationTest {

  private static final String INCOMING = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
  private static final Caller ASKER = new Caller("asker-7", "client", Set.of("user"), 1L, "keycloak-token");

  private static final FakeAddon ADDON = start(FakeAddon::new);
  private static final FakeCore CORE = start(FakeCore::new);
  /** {@code http.url} of every finished HTTP observation, as it would be exported. */
  private static final List<String> HTTP_URLS = new CopyOnWriteArrayList<>();

  private static final List<SpanData> SPANS = new CopyOnWriteArrayList<>();

  @TestConfiguration
  static class RecordHttpUrls {
    @Bean
    SpanExporter recordSpans() {
      return new SpanExporter() {
        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
          SPANS.addAll(spans);
          return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
          return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
          return CompletableResultCode.ofSuccess();
        }
      };
    }

    @Bean
    ObservationHandler<Observation.Context> recordHttpUrls() {
      return new ObservationHandler<>() {
        @Override
        public void onStop(Observation.Context context) {
          var url = context.getHighCardinalityKeyValue("http.url");
          if (url != null) {
            HTTP_URLS.add(url.getValue());
          }
        }

        @Override
        public boolean supportsContext(Observation.Context context) {
          return true;
        }
      };
    }
  }

  @Autowired MockMvc mvc;
  @Autowired SdkTracerProvider tracerProvider;
  @Autowired AddonDiscovery discovery;
  @Autowired EnablementService enablement;
  @Autowired AddonTokenIssuer issuer;
  @Autowired TechnicalClientToken technicalToken;
  @MockitoBean AgencyMembership membership;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("addons.discovery.static-addons", () -> ADDON.baseUrl().toString());
    registry.add("addons.tenant-service.base-url", () -> CORE.baseUrl().toString());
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
    enablement.setGlobal("demo", true, "test");
    enablement.setForTenant("demo", 1L, true, "test");
    discovery.refresh();
    technicalToken.invalidate();
  }

  @Test
  void continuesTheCallersTraceToPlatformServices() throws Exception {
    mvc.perform(
            get("/addons/host/gates")
                .header("Authorization", "Bearer " + issuer.issue("demo", ASKER, null, null, null))
                .header("traceparent", INCOMING))
        .andExpect(status().isOk());

    assertThat(CORE.lastTokenRequest.get("traceparent")).startsWith("00-0af7651916cd43dd8448eb211c80319c-");
    assertThat(CORE.lastGateRequest.get("traceparent")).startsWith("00-0af7651916cd43dd8448eb211c80319c-");
  }

  @Test
  void exportsNoConcreteUrls() throws Exception {
    // Own tenant: gate answers are cached per tenant, and this test needs the outbound call.
    enablement.setForTenant("demo", 2L, true, "test");
    var caller = new Caller("asker-8", "client", Set.of("user"), 2L, "keycloak-token");
    HTTP_URLS.clear();
    mvc.perform(
            get("/addons/host/gates")
                .header("Authorization", "Bearer " + issuer.issue("demo", caller, null, null, null)))
        .andExpect(status().isOk());

    // Inbound: redacted; outbound (token + gate call): the core service's origin only.
    assertThat(HTTP_URLS).contains("redacted", CORE.baseUrl().toString());
    assertThat(HTTP_URLS).allMatch(url -> url.equals("redacted") || url.matches("https?://[^/?#]+"));
  }

  @Test
  void aFailedCallExportsAndLogsNoConcreteUrl(CapturedOutput output) throws Exception {
    enablement.setForTenant("demo", 3L, true, "test");
    var caller = new Caller("asker-9", "client", Set.of("user"), 3L, "keycloak-token");
    tracerProvider.forceFlush().join(5, TimeUnit.SECONDS);
    SPANS.clear();
    CORE.gateDown = true;
    try {
      mvc.perform(
              get("/addons/host/gates")
                  .header("Authorization", "Bearer " + issuer.issue("demo", caller, null, null, null)))
          .andExpect(status().isBadGateway());
    } finally {
      CORE.gateDown = false;
    }
    tracerProvider.forceFlush().join(5, TimeUnit.SECONDS);

    var events = SPANS.stream().flatMap(span -> span.getEvents().stream()).map(e -> e.getAttributes().toString()).toList();
    assertThat(events).anyMatch(event -> event.contains("ResourceAccessException"));
    assertThat(events).noneMatch(event -> event.contains("/tenantadmin/") || event.contains("exception.message"));
    assertThat(SPANS).allMatch(span -> span.getStatus().getDescription().isEmpty());
    assertThat(SPANS).noneMatch(span -> span.getAttributes().toString().contains("/tenantadmin/"));
    assertThat(output).contains("core service not reachable").doesNotContain("/tenantadmin/3");
  }

  @Test
  void sendsNoTraceContextToAnAddon() throws Exception {
    when(membership.belongsTo(any(), eq(10L))).thenReturn(true);

    mvc.perform(
            get("/addons/demo/api/entries")
                .with(jwt().jwt(j -> j.subject("user-1").claim("tenantId", 1L)
                    .claim("realm_access", Map.of("roles", List.of("consultant")))))
                .header("X-Oriso-Agency-Id", "10")
                .header("traceparent", INCOMING)
                .header("tracestate", "vendor=value"))
        .andExpect(status().is2xxSuccessful());

    assertThat(ADDON.lastRequest).containsKey("uri");
    assertThat(ADDON.lastRequest.keySet())
        .noneMatch(key -> key.equals("header:traceparent") || key.equals("header:tracestate")
            || key.equals("header:baggage") || key.startsWith("header:b3") || key.startsWith("header:x-b3"));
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
