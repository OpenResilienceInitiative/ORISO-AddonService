package org.oriso.addonservice;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Use a real servlet container because MockMvc does not redispatch errors to Spring Boot. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@ActiveProfiles("test")
class PublicErrorDispatchIntegrationTest {

  @LocalServerPort int port;
  @Autowired JsonMapper json;

  private HttpResponse<String> get(String path, String tenantId) throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
        .header("Accept", "application/json")
        .timeout(Duration.ofSeconds(10));
    if (tenantId != null) {
      request.header("X-Oriso-Tenant-Id", tenantId);
    }
    try (var client = HttpClient.newHttpClient()) {
      return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  @ParameterizedTest
  @CsvSource({
      "/addons/public/registration, 400,",
      "/addons/public/registration?tenantId=not-a-number, 400,",
      "/addons/unknown/ui/missing.js, 404,",
      "/addons/unknown/public/api/x, 400,",
      "/addons/unknown/public/api/x, 404, 1"
  })
  void publicErrorsKeepTheirStatusWithoutDiagnosticDetails(String path, int status, String tenantId)
      throws Exception {
    var response = get(path, tenantId);
    assertThat(response.statusCode()).isEqualTo(status);
    assertThat(response.headers().firstValue("WWW-Authenticate")).isEmpty();
    JsonNode body = json.readTree(response.body());
    assertThat(body.path("status").asInt()).isEqualTo(status);
    assertThat(body.propertyNames()).doesNotContain("exception", "message", "trace", "errors");
    assertThat(response.body()).doesNotContain("not-a-number", "org.springframework", "org.oriso");
  }

  @ParameterizedTest
  @ValueSource(strings = {"/error", "/addons/unknown/api/x", "/addons/host/context"})
  void directRequestsStillRequireAuthentication(String path) throws Exception {
    assertThat(get(path, null).statusCode()).isEqualTo(401);
  }

  @Test
  void validRegistrationWithoutAnAddonStillReturnsNoContent() throws Exception {
    assertThat(get("/addons/public/registration?tenantId=1", null).statusCode()).isEqualTo(204);
  }
}
