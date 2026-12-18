package org.oriso.addonservice.config;

import io.micrometer.common.KeyValue;
import java.net.URI;
import java.util.Locale;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.observation.ClientRequestObservationContext;
import org.springframework.http.client.observation.DefaultClientRequestObservationConvention;
import org.springframework.http.server.observation.DefaultServerRequestObservationConvention;
import org.springframework.http.server.observation.ServerRequestObservationContext;

/**
 * Keeps concrete URLs out of exported spans: paths and query strings carry user, session and tenant
 * ids (e.g. {@code /users/addon-context?userId=...}). Same rules as UserService (ORISO-Helm#1196):
 * outbound spans keep only the dependency's origin, inbound spans name the route by its template.
 */
@Configuration(proxyBeanMethods = false)
public class SpanUrlRedaction {

  @Bean
  ClientUrlConvention clientRequestObservationConvention() {
    return new ClientUrlConvention();
  }

  @Bean
  ServerUrlConvention serverRequestObservationConvention() {
    return new ServerUrlConvention();
  }

  static final class ClientUrlConvention extends DefaultClientRequestObservationConvention {

    @Override
    protected KeyValue requestUri(ClientRequestObservationContext context) {
      return KeyValue.of("http.url", origin(context.getCarrier() == null ? null : context.getCarrier().getURI()));
    }

    static String origin(URI uri) {
      if (uri == null || uri.getScheme() == null || uri.getHost() == null) {
        return "relative-uri";
      }
      String host = uri.getHost().toLowerCase(Locale.ROOT);
      String port = uri.getPort() < 0 ? "" : ":" + uri.getPort();
      return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + host + port;
    }
  }

  static final class ServerUrlConvention extends DefaultServerRequestObservationConvention {

    private static final KeyValue REDACTED = KeyValue.of("http.url", "redacted");

    @Override
    protected KeyValue httpUrl(ServerRequestObservationContext context) {
      return REDACTED;
    }
  }
}
