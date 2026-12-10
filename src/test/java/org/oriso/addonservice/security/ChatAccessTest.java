package org.oriso.addonservice.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.oriso.addonservice.config.AddonProperties;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class ChatAccessTest {

  private final Caller counsellor =
      new Caller("consultant-1", "berater", Set.of("consultant"), 1L, "user-token");
  private final AtomicInteger calls = new AtomicInteger();
  private int status;
  private String body;
  private volatile String authorization;
  private HttpServer userService;
  private ChatAccess chats;

  @BeforeEach
  void start() throws Exception {
    userService = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    userService.createContext(
        "/users/chat/room/",
        exchange -> {
          calls.incrementAndGet();
          authorization = exchange.getRequestHeaders().getFirst("Authorization");
          if (status == 204) {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
          }
          byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(status, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    userService.start();
    URI baseUrl = URI.create("http://127.0.0.1:" + userService.getAddress().getPort());
    var properties =
        new AddonProperties(
            "/service/addons",
            null,
            null,
            null,
            new AddonProperties.UserService(
                baseUrl,
                "/users/data",
                Duration.ofSeconds(60),
                "/users/event-notifications/addon",
                "/users/addon-context",
                Duration.ofSeconds(30)),
            null,
            null,
            null,
            null,
            null,
            null,
            null);
    chats = new ChatAccess(properties, Clock.systemUTC());
  }

  @AfterEach
  void stop() {
    userService.stop(0);
  }

  private static String chat(long id, String agencies) {
    return "{\"sessions\":[{\"chat\":{\"id\":" + id + ",\"topic\":\"Team\",\"assignedAgencies\":" + agencies + "}}]}";
  }

  @Test
  void returnsTheAssignedAgenciesOfAChatTheCounsellorIsAMemberOf() {
    status = 200;
    body = chat(7, "[{\"id\":10,\"name\":\"A\"},{\"id\":11}]");

    assertThat(chats.find(counsellor, 7)).contains(new ChatAccess.ChatInfo(Set.of(10L, 11L)));
    assertThat(authorization).isEqualTo("Bearer user-token");
  }

  @Test
  void aChatWithoutAssignedAgenciesHasNone() {
    status = 200;
    body = chat(7, "null");

    assertThat(chats.find(counsellor, 7)).contains(new ChatAccess.ChatInfo(Set.of()));
  }

  @Test
  void anAnswerForAnotherChatIsNoAccess() {
    status = 200;
    body = chat(8, "[{\"id\":10}]");

    assertThat(chats.find(counsellor, 7)).isEmpty();
  }

  @Test
  void nonMemberAndMissingChatAreEmptyAndCached() {
    status = 403;
    body = "{}";
    assertThat(chats.find(counsellor, 7)).isEmpty();
    assertThat(chats.find(counsellor, 7)).isEmpty();

    status = 204;
    assertThat(chats.find(counsellor, 8)).isEmpty();
    assertThat(chats.find(counsellor, 8)).isEmpty();
    assertThat(calls).hasValue(2);
  }

  @Test
  void userServiceFailureIsABadGatewayAndNotCached() {
    status = 500;
    body = "{}";

    assertThatThrownBy(() -> chats.find(counsellor, 7))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.BAD_GATEWAY);

    status = 200;
    body = chat(7, "[{\"id\":10}]");
    assertThat(chats.find(counsellor, 7)).map(ChatAccess.ChatInfo::agencyIds).contains(Set.of(10L));
    assertThat(calls).hasValue(2);
  }
}
