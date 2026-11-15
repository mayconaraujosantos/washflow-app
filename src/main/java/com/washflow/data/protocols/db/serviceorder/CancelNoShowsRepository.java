package com.washflow.data.protocols.db.serviceorder;

import java.time.Instant;

/**
 * Port for the end-of-day no-show sweep, across every lava-jato: each one's own closing hour and
 * the Manaus date of the appointment decide when it is overdue.
 */
public interface CancelNoShowsRepository {

  /** Cancels the {@code AGENDADO} orders whose day closed at or before {@code now}. */
  int cancelNoShows(Instant now);
}
