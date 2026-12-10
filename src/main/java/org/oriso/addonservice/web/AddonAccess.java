package org.oriso.addonservice.web;

import java.util.Set;
import org.oriso.addonservice.enablement.EnablementService;
import org.oriso.addonservice.host.ContextService;
import org.oriso.addonservice.registry.AddonRegistry;
import org.oriso.addonservice.registry.RegisteredAddon;
import org.oriso.addonservice.security.AgencyMembership;
import org.oriso.addonservice.security.Caller;
import org.oriso.addonservice.security.ChatAccess;
import org.oriso.addonservice.security.Role;
import org.oriso.addonservice.security.SessionAccess;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Decides whether a caller may use an add-on, optionally in the context of an agency, a session or
 * a group chat.
 */
@Component
public class AddonAccess {

  /** Set by the web app when an add-on is used inside an agency context, e.g. a session. */
  public static final String AGENCY_HEADER = "X-Oriso-Agency-Id";

  /** Set by the web app when an add-on is used for one session (case view, client profile, chat menu). */
  public static final String SESSION_HEADER = "X-Oriso-Session-Id";

  /**
   * Set by the web app when an add-on is used in a counsellor group chat (Interna/team chat). A
   * chat id is never accepted in {@link #SESSION_HEADER}.
   */
  public static final String CHAT_HEADER = "X-Oriso-Chat-Id";

  private final AddonRegistry registry;
  private final EnablementService enablement;
  private final AgencyMembership membership;
  private final SessionAccess sessions;
  private final ChatAccess chats;
  private final ContextService contexts;

  public AddonAccess(
      AddonRegistry registry,
      EnablementService enablement,
      AgencyMembership membership,
      SessionAccess sessions,
      ChatAccess chats,
      ContextService contexts) {
    this.registry = registry;
    this.enablement = enablement;
    this.membership = membership;
    this.sessions = sessions;
    this.chats = chats;
    this.contexts = contexts;
  }

  public Granted require(String name, Caller caller, String agencyHeader, String sessionHeader) {
    return require(name, caller, agencyHeader, sessionHeader, null);
  }

  /**
   * With a chat header the chat decides: the add-on must be on for the Träger and for at least one
   * of the chat's agencies (or the Träger switch alone when the chat has none).
   */
  public Granted require(
      String name, Caller caller, String agencyHeader, String sessionHeader, String chatHeader) {
    RegisteredAddon addon =
        registry
            .find(name)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown add-on"));
    ChatContext chat = chatContext(caller, sessionHeader, chatHeader);
    if (chat != null) {
      if (!isEnabled(name, caller, chat.agencyIds())) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Add-on not enabled");
      }
      return new Granted(addon, chat.agencyId(), null, chat);
    }
    SessionContext session = sessionContext(caller, sessionHeader);
    Long agencyId =
        session != null && session.agencyId() != null ? session.agencyId() : agencyContext(caller, agencyHeader);
    if (!enablement.isEnabled(name, caller.tenantId(), agencyId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Add-on not enabled");
    }
    return new Granted(addon, agencyId, session, null);
  }

  /** Parses and verifies the agency header; null when the request has no agency context. */
  public Long agencyContext(Caller caller, String agencyHeader) {
    if (agencyHeader == null || agencyHeader.isBlank()) {
      return null;
    }
    long agencyId = parse(agencyHeader, AGENCY_HEADER);
    if (!membership.belongsTo(caller, agencyId)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not a member of this agency");
    }
    return agencyId;
  }

  /**
   * Verifies the session header; null without one. A counsellor must be allowed to see the
   * session (UserService answers with its client); a client must own it, within their Träger.
   * Other roles carry no session context.
   */
  public SessionContext sessionContext(Caller caller, String sessionHeader) {
    if (sessionHeader == null || sessionHeader.isBlank()) {
      return null;
    }
    if (caller.hasRole(Role.CONSULTANT)) {
      long sessionId = parse(sessionHeader, SESSION_HEADER);
      SessionAccess.SessionInfo session =
          sessions
              .find(caller, sessionId)
              .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "No access to this session"));
      return new SessionContext(sessionId, session.askerId(), session.agencyId());
    }
    if (caller.hasRole(Role.ASKER)) {
      long sessionId = parse(sessionHeader, SESSION_HEADER);
      if (caller.tenantId() == null) {
        throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No access to this session");
      }
      var own =
          contexts
              .ownSession(caller.userId(), caller.tenantId(), sessionId)
              .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "No access to this session"));
      return new SessionContext(sessionId, null, own.agencyId());
    }
    return null;
  }

  /**
   * Verifies the chat header; null without one. Only counsellors open add-ons in a group chat, and
   * UserService must confirm they are a member. A request cannot carry a session and a chat.
   */
  public ChatContext chatContext(Caller caller, String sessionHeader, String chatHeader) {
    if (chatHeader == null || chatHeader.isBlank()) {
      return null;
    }
    if (sessionHeader != null && !sessionHeader.isBlank()) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, SESSION_HEADER + " and " + CHAT_HEADER + " cannot be combined");
    }
    long chatId = parse(chatHeader, CHAT_HEADER);
    if (!caller.hasRole(Role.CONSULTANT)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No access to this chat");
    }
    ChatAccess.ChatInfo chat =
        chats
            .find(caller, chatId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "No access to this chat"));
    return new ChatContext(chatId, chat.agencyIds());
  }

  /**
   * The agencies that decide what the registry lists: the chat's agencies for a chat header, the
   * session's agency for a counsellor's session header, else the verified agency header, else all
   * of the caller's own agencies.
   */
  public RegistryContext registryContext(Caller caller, String agencyHeader, String sessionHeader) {
    return registryContext(caller, agencyHeader, sessionHeader, null);
  }

  public RegistryContext registryContext(
      Caller caller, String agencyHeader, String sessionHeader, String chatHeader) {
    ChatContext chat = chatContext(caller, sessionHeader, chatHeader);
    if (chat != null) {
      return new RegistryContext(chat.agencyIds(), chat.agencyId(), null, chat);
    }
    SessionContext session = sessionContext(caller, sessionHeader);
    if (session != null && session.agencyId() != null) {
      return new RegistryContext(Set.of(session.agencyId()), session.agencyId(), session, null);
    }
    Long agencyId = agencyContext(caller, agencyHeader);
    if (agencyId != null) {
      return new RegistryContext(Set.of(agencyId), agencyId, session, null);
    }
    return new RegistryContext(membership.requireAgenciesOf(caller), null, session, null);
  }

  /** Listed if enabled for at least one agency; without any agency the Träger switch decides. */
  public boolean isEnabled(String addon, Caller caller, RegistryContext context) {
    return isEnabled(addon, caller, context.agencies());
  }

  private boolean isEnabled(String addon, Caller caller, Set<Long> agencies) {
    if (agencies.isEmpty()) {
      return enablement.isEnabled(addon, caller.tenantId(), null);
    }
    return agencies.stream().anyMatch(agencyId -> enablement.isEnabled(addon, caller.tenantId(), agencyId));
  }

  private static long parse(String value, String header) {
    try {
      return Long.parseLong(value.trim());
    } catch (NumberFormatException e) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid " + header);
    }
  }

  public record SessionContext(long sessionId, String askerId, Long agencyId) {}

  /** A group chat the counsellor is a member of, with the agencies it is assigned to. */
  public record ChatContext(long chatId, Set<Long> agencyIds) {

    /** The chat's agency when it has exactly one, else null (the token then carries none). */
    public Long agencyId() {
      return agencyIds.size() == 1 ? agencyIds.iterator().next() : null;
    }
  }

  /**
   * {@code agencyId} is the single agency of the request, null when it lists the caller's own or a
   * chat's several agencies. {@code chat} is set for a chat header; then {@code session} is null.
   */
  public record RegistryContext(Set<Long> agencies, Long agencyId, SessionContext session, ChatContext chat) {

    public Long chatId() {
      return chat == null ? null : chat.chatId();
    }
  }

  public record Granted(RegisteredAddon addon, Long agencyId, SessionContext session, ChatContext chat) {

    public Long chatId() {
      return chat == null ? null : chat.chatId();
    }
  }
}
