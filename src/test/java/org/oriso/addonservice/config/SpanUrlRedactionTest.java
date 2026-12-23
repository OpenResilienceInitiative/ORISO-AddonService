package org.oriso.addonservice.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.observation.ClientRequestObservationContext;
import org.springframework.http.server.observation.ServerRequestObservationContext;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class SpanUrlRedactionTest {

  @Test
  void outboundSpanKeepsOnlyTheOrigin() {
    var request =
        new MockClientHttpRequest(
            HttpMethod.GET,
            URI.create("http://userservice.caritas:8080/users/addon-context?userId=2ccb5a23-2fce&tenantId=1"));
    var context = new ClientRequestObservationContext(request);

    var url = new SpanUrlRedaction.ClientUrlConvention().getHighCardinalityKeyValues(context);

    assertThat(url.stream().filter(kv -> kv.getKey().equals("http.url")).findFirst().orElseThrow().getValue())
        .isEqualTo("http://userservice.caritas:8080");
  }

  @Test
  void originHandlesMissingPartsAndIpv6() {
    assertThat(SpanUrlRedaction.ClientUrlConvention.origin(URI.create("/users/data?userId=1"))).isEqualTo("relative-uri");
    assertThat(SpanUrlRedaction.ClientUrlConvention.origin(null)).isEqualTo("relative-uri");
    assertThat(SpanUrlRedaction.ClientUrlConvention.origin(URI.create("HTTPS://Keycloak/auth?code=x")))
        .isEqualTo("https://keycloak");
    assertThat(SpanUrlRedaction.ClientUrlConvention.origin(URI.create("http://[::1]:8080/x?y=1")))
        .isEqualTo("http://[::1]:8080");
  }

  @Test
  void inboundSpanRedactsTheConcretePath() {
    var request = new MockHttpServletRequest("GET", "/addons/demo/api/sessions/4711");
    request.setQueryString("askerId=asker-7");
    var context = new ServerRequestObservationContext(request, new MockHttpServletResponse());

    var url = new SpanUrlRedaction.ServerUrlConvention().getHighCardinalityKeyValues(context);

    assertThat(url.stream().filter(kv -> kv.getKey().equals("http.url")).findFirst().orElseThrow().getValue())
        .isEqualTo("redacted");
  }
}
