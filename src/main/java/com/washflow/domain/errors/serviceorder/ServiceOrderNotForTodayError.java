package com.washflow.domain.errors.serviceorder;

import com.washflow.domain.errors.common.ConflictError;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * The car only enters the yard on the day it was booked for (Manaus date): received a day early it
 * would wait overnight, and a late arrival belongs to a new entry, not to the missed appointment.
 */
public class ServiceOrderNotForTodayError extends ConflictError {

  private static final ZoneId STORE_ZONE = ZoneId.of("America/Manaus");
  private static final DateTimeFormatter DAY_AND_TIME =
      DateTimeFormatter.ofPattern("dd/MM 'às' HH:mm");

  public ServiceOrderNotForTodayError(Instant scheduledAt) {
    super(
        "SERVICE_ORDER_NOT_FOR_TODAY",
        "Este carro está agendado para "
            + DAY_AND_TIME.format(scheduledAt.atZone(STORE_ZONE))
            + "; só dá para recebê-lo no pátio nesse dia. Se ele chegou em outro dia, cancele o"
            + " agendamento e registre uma nova entrada.");
  }
}
