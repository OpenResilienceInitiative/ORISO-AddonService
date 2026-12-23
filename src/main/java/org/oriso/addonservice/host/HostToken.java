package org.oriso.addonservice.host;

import java.util.List;
import org.oriso.addonservice.security.Role;
import org.oriso.addonservice.token.AddonTokenIssuer;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;

/** The claims of an add-on token, as an add-on backend presents it to the host API. */
public record HostToken(
    String addon,
    String userId,
    String username,
    List<String> roles,
    Long tenantId,
    Long agencyId,
    Long sessionId,
    String askerId) {

  public static HostToken from(Jwt jwt) {
    List<String> audience = jwt.getAudience();
    if (audience == null || audience.size() != 1) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Token is not for one add-on");
    }
    List<String> roles = jwt.getClaimAsStringList("roles");
    return new HostToken(
        audience.getFirst(),
        jwt.getSubject(),
        jwt.getClaimAsString("username"),
        roles == null ? List.of() : List.copyOf(roles),
        number(jwt.getClaim("tenantId")),
        number(jwt.getClaim("agencyId")),
        number(jwt.getClaim("sessionId")),
        jwt.getClaimAsString("askerId"));
  }

  public boolean isAnonymous() {
    return roles.contains(Role.ANONYMOUS);
  }

  /** The add-on's own token (POST /addons/service-token): no user behind it. */
  public boolean isAddon() {
    return roles.contains(AddonTokenIssuer.ADDON_ROLE);
  }

  /**
   * Visitors in the registration have no account, and an add-on acting on its own has no user:
   * nothing personal can be read or written for them.
   */
  public HostToken requireUser() {
    if (isAnonymous() || isAddon() || userId == null) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not available without a user in the token");
    }
    return this;
  }

  public long requireTenant() {
    if (tenantId == null) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No Träger in token");
    }
    return tenantId;
  }

  private static Long number(Object claim) {
    return claim instanceof Number number ? number.longValue() : null;
  }
}
