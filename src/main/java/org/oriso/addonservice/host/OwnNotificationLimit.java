package org.oriso.addonservice.host;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.oriso.addonservice.config.ServiceAccessProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * How many notifications an add-on may send per Träger and day with its own token. A brake against
 * an add-on that runs away, not an exact quota: each AddonService replica counts for itself, and
 * the count starts again with a restart.
 */
@Component
public class OwnNotificationLimit {

  private final int perDay;
  private final Clock clock;
  private final ConcurrentHashMap<String, AtomicInteger> counts = new ConcurrentHashMap<>();
  private volatile LocalDate day;

  public OwnNotificationLimit(ServiceAccessProperties properties, Clock clock) {
    this.perDay = properties.notificationsPerDay();
    this.clock = clock;
  }

  /** Counts one notification, or answers 429 once the day's limit is used up. */
  public void take(String addon, long tenantId) {
    LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
    if (!today.equals(day)) {
      synchronized (this) {
        if (!today.equals(day)) {
          counts.clear();
          day = today;
        }
      }
    }
    var count = counts.computeIfAbsent(addon + "/" + tenantId, key -> new AtomicInteger());
    if (count.incrementAndGet() > perDay) {
      count.decrementAndGet();
      throw new ResponseStatusException(
          HttpStatus.TOO_MANY_REQUESTS,
          "Add-on '" + addon + "' has sent " + perDay + " notifications of its own today for Träger " + tenantId);
    }
  }

  /** Gives back a notification that was not delivered. */
  public void giveBack(String addon, long tenantId) {
    var count = counts.get(addon + "/" + tenantId);
    if (count != null && count.get() > 0) {
      count.decrementAndGet();
    }
  }
}
