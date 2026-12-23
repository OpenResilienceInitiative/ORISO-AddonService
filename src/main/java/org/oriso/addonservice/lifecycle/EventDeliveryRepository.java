package org.oriso.addonservice.lifecycle;

import java.time.Instant;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface EventDeliveryRepository extends JpaRepository<EventDelivery, Long> {

  boolean existsByEventIdAndAddonName(String eventId, String addonName);

  @Query(
      "select d from EventDelivery d where d.deliveredAt is null and d.failedAt is null"
          + " and d.nextAttemptAt <= :now order by d.nextAttemptAt")
  List<EventDelivery> findDue(@Param("now") Instant now, Pageable page);

  List<EventDelivery> findByEventId(String eventId);

  /** Marks the event as notified for the add-on unless it already is; returns 1 if it was marked now. */
  @Transactional
  @Modifying
  @Query(
      "update EventDelivery d set d.notifiedAt = :now"
          + " where d.eventId = :eventId and d.addonName = :addon and d.notifiedAt is null")
  int markNotified(@Param("eventId") String eventId, @Param("addon") String addon, @Param("now") Instant now);

  @Transactional
  @Modifying
  @Query(
      "update EventDelivery d set d.notifiedAt = null"
          + " where d.eventId = :eventId and d.addonName = :addon and d.notifiedAt = :at")
  int unmarkNotified(@Param("eventId") String eventId, @Param("addon") String addon, @Param("at") Instant at);
}
