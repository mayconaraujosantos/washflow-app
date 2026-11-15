package com.washflow.application.jobs;

import com.washflow.domain.usecases.serviceorder.CancelNoShows;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Every five minutes, cancels the appointments whose day already closed without the car arriving
 * ({@code NO_SHOW}). Safe with several replicas: the cancel is a compare-and-set.
 */
public final class NoShowJob {

  private static final Logger LOGGER = LoggerFactory.getLogger(NoShowJob.class);
  private static final long PERIOD_MINUTES = 5;

  private NoShowJob() {}

  public static void start(CancelNoShows noShows) {
    ScheduledExecutorService scheduler =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "no-shows");
              thread.setDaemon(true);
              return thread;
            });
    scheduler.scheduleWithFixedDelay(() -> run(noShows), 1, PERIOD_MINUTES, TimeUnit.MINUTES);
  }

  static void run(CancelNoShows noShows) {
    // An exception escaping here would cancel every later run of the scheduler.
    try {
      int cancelled = noShows.cancelDue();
      if (cancelled > 0) {
        LOGGER.info("event=no_shows_cancelled count={}", cancelled);
      }
    } catch (RuntimeException e) {
      LOGGER.error("event=no_shows_failed", e);
    }
  }
}
