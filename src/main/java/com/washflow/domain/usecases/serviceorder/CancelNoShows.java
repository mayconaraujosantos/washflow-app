package com.washflow.domain.usecases.serviceorder;

/**
 * Cancels, with reason {@code NO_SHOW}, every appointment still {@code AGENDADO} once its day's
 * closing time has passed: the car never arrived, so it stops showing in the yard and frees the
 * plate. Runs for every lava-jato at once, outside any request. Implemented by {@code
 * DbCancelNoShows}.
 */
public interface CancelNoShows {

  /** Returns how many appointments were cancelled. */
  int cancelDue();
}
