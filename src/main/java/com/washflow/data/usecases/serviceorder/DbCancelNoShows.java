package com.washflow.data.usecases.serviceorder;

import com.washflow.data.protocols.db.serviceorder.CancelNoShowsRepository;
import com.washflow.domain.usecases.serviceorder.CancelNoShows;
import java.time.Clock;
import java.time.Instant;

/**
 * One compare-and-set {@code UPDATE} (status still {@code AGENDADO}): a car the manager receives at
 * the same moment wins or loses cleanly, and several replicas never cancel twice.
 */
public class DbCancelNoShows implements CancelNoShows {

  private final CancelNoShowsRepository repository;
  private final Clock clock;

  public DbCancelNoShows(CancelNoShowsRepository repository, Clock clock) {
    this.repository = repository;
    this.clock = clock;
  }

  @Override
  public int cancelDue() {
    return repository.cancelNoShows(Instant.now(clock));
  }
}
