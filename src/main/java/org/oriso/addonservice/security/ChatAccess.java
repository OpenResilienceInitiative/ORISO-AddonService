package org.oriso.addonservice.security;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.oriso.addonservice.config.AddonProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

/**
 * Checks that a counsellor is a member of a group chat (Interna/team chat), by asking UserService
 * ({@code GET /users/chat/room/{chatId}}) with the counsellor's own token, and returns the agencies
 * the chat is assigned to. UserService answers 403 for chats the caller is not a member of and 204
 * for chats that do not exist; both mean no access here.
 */
@Component
public class ChatAccess {

  private static final Logger log = LoggerFactory.getLogger(ChatAccess.class);

  private final RestClient userService;
  private final AddonProperties.UserService properties;
  private final Clock clock;
  private final Map<String, Cached> cache = new ConcurrentHashMap<>();

  public ChatAccess(AddonProperties properties, Clock clock) {
    this.properties = properties.userService();
    this.userService = RestClient.builder().baseUrl(this.properties.baseUrl().toString()).build();
    this.clock = clock;
  }

  /** The chat's assigned agencies, or empty when the caller is not a member or the chat is unknown. */
  public Optional<ChatInfo> find(Caller caller, long chatId) {
    Instant now = clock.instant();
    cache.values().removeIf(entry -> entry.expiresAt.isBefore(now));
    String key = caller.accessToken() + "#" + chatId;
    Cached cached = cache.get(key);
    if (cached != null) {
      return cached.chat;
    }
    Optional<ChatInfo> chat = fetch(caller, chatId);
    cache.put(key, new Cached(chat, now.plus(properties.cacheTtl())));
    return chat;
  }

  private Optional<ChatInfo> fetch(Caller caller, long chatId) {
    try {
      ResponseEntity<Map> response =
          userService
              .get()
              .uri("/users/chat/room/{id}", chatId)
              .header("Authorization", "Bearer " + caller.accessToken())
              .retrieve()
              .toEntity(Map.class);
      if (response.getStatusCode().value() == 204 || response.getBody() == null) {
        return Optional.empty();
      }
      return chatOf(response.getBody(), chatId);
    } catch (RestClientResponseException e) {
      HttpStatusCode status = e.getStatusCode();
      if (status.value() == 403 || status.value() == 404) {
        return Optional.empty();
      }
      log.warn("UserService answered {} for chat {}", status.value(), chatId);
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Chat check failed");
    } catch (RestClientException e) {
      log.warn("Could not check chat {} with UserService: {}", chatId, e.getMessage());
      throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Chat check failed");
    }
  }

  /** {@code {"sessions":[{"chat":{"id":…,"assignedAgencies":[{"id":…}]}}]}}, the entry for this chat. */
  private static Optional<ChatInfo> chatOf(Map<?, ?> body, long chatId) {
    if (!(body.get("sessions") instanceof List<?> sessions)) {
      return Optional.empty();
    }
    for (Object entry : sessions) {
      if (entry instanceof Map<?, ?> session
          && session.get("chat") instanceof Map<?, ?> chat
          && chat.get("id") instanceof Number id
          && id.longValue() == chatId) {
        Set<Long> agencies = new LinkedHashSet<>();
        if (chat.get("assignedAgencies") instanceof List<?> assigned) {
          for (Object agency : assigned) {
            if (agency instanceof Map<?, ?> map && map.get("id") instanceof Number agencyId) {
              agencies.add(agencyId.longValue());
            }
          }
        }
        return Optional.of(new ChatInfo(Set.copyOf(agencies)));
      }
    }
    return Optional.empty();
  }

  public record ChatInfo(Set<Long> agencyIds) {}

  private record Cached(Optional<ChatInfo> chat, Instant expiresAt) {}
}
