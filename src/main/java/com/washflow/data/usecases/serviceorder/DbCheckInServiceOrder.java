package com.washflow.data.usecases.serviceorder;

import com.washflow.data.protocols.db.serviceorder.LoadServiceOrderByIdRepository;
import com.washflow.data.protocols.db.serviceorder.UpdateServiceOrderStatusRepository;
import com.washflow.data.protocols.db.shared.DuplicateKeyError;
import com.washflow.data.usecases.shared.SchedulingRules;
import com.washflow.domain.entities.serviceorder.ServiceOrder;
import com.washflow.domain.entities.serviceorder.ServiceOrderStatus;
import com.washflow.domain.errors.serviceorder.InvalidServiceOrderStatusError;
import com.washflow.domain.errors.serviceorder.ServiceOrderNotForTodayError;
import com.washflow.domain.errors.serviceorder.ServiceOrderNotFoundError;
import com.washflow.domain.errors.serviceorder.YardClosedError;
import com.washflow.domain.errors.vehicle.VehicleAlreadyInYardError;
import com.washflow.domain.usecases.serviceorder.AssignWasher;
import com.washflow.domain.usecases.serviceorder.CheckInServiceOrder;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.function.Supplier;

/**
 * Only talks to {@code data.protocols.db} ports, same as {@code DbScheduleServiceOrder} - never to
 * JDBI, Postgres, or anything else concrete.
 *
 * <p>The car enters the yard only on the day it was booked for and while the lava-jato is open
 * (Manaus time): received the evening before, it would sit in the queue overnight.
 */
public class DbCheckInServiceOrder implements CheckInServiceOrder {

  private final LoadServiceOrderByIdRepository loadServiceOrderByIdRepository;
  private final UpdateServiceOrderStatusRepository updateServiceOrderStatusRepository;
  private final AssignWasher assignWasher;
  private final Supplier<SchedulingRules.Hours> hours;
  private final Clock clock;

  public DbCheckInServiceOrder(
      LoadServiceOrderByIdRepository loadServiceOrderByIdRepository,
      UpdateServiceOrderStatusRepository updateServiceOrderStatusRepository,
      AssignWasher assignWasher,
      Supplier<SchedulingRules.Hours> hours,
      Clock clock) {
    this.loadServiceOrderByIdRepository = loadServiceOrderByIdRepository;
    this.updateServiceOrderStatusRepository = updateServiceOrderStatusRepository;
    this.assignWasher = assignWasher;
    this.hours = hours;
    this.clock = clock;
  }

  @Override
  public ServiceOrder checkIn(Params params)
      throws ServiceOrderNotFoundError, InvalidServiceOrderStatusError {
    ServiceOrder serviceOrder =
        loadServiceOrderByIdRepository
            .loadById(params.serviceOrderId())
            .orElseThrow(() -> new ServiceOrderNotFoundError(params.serviceOrderId()));

    if (serviceOrder.status() != ServiceOrderStatus.SCHEDULED) {
      throw new InvalidServiceOrderStatusError(serviceOrder.status(), ServiceOrderStatus.SCHEDULED);
    }
    checkReceivableNow(serviceOrder.scheduledAt());
    if (params.washerId() != null) {
      // Reserved first, so an invalid washer never lets the car in half-done.
      assignWasher.assign(new AssignWasher.Params(params.serviceOrderId(), params.washerId()));
    }

    try {
      // Compare-and-set: a concurrent request may have moved the order since it was loaded.
      return updateServiceOrderStatusRepository
          .updateStatus(
              params.serviceOrderId(),
              ServiceOrderStatus.SCHEDULED,
              ServiceOrderStatus.WAITING_IN_YARD,
              null)
          .orElseThrow(() -> changedConcurrently(params.serviceOrderId()));
    } catch (DuplicateKeyError e) {
      // The same car is already in the yard with another open order.
      throw new VehicleAlreadyInYardError(
          serviceOrder.details() == null ? null : serviceOrder.details().vehiclePlate());
    }
  }

  private void checkReceivableNow(Instant scheduledAt) {
    ZonedDateTime now = Instant.now(clock).atZone(SchedulingRules.STORE_ZONE);
    if (!now.toLocalDate().equals(scheduledAt.atZone(SchedulingRules.STORE_ZONE).toLocalDate())) {
      throw new ServiceOrderNotForTodayError(scheduledAt);
    }
    SchedulingRules.Hours current = hours.get();
    if ((DayOfWeek.SUNDAY.equals(now.getDayOfWeek()) && !current.openOnSunday())
        || now.getHour() < current.openingHour()
        || now.getHour() >= current.closingHour()) {
      throw new YardClosedError(
          current.openingHour(), current.closingHour(), current.openOnSunday());
    }
  }

  private InvalidServiceOrderStatusError changedConcurrently(java.util.UUID id) {
    ServiceOrderStatus current =
        loadServiceOrderByIdRepository
            .loadById(id)
            .map(ServiceOrder::status)
            .orElse(ServiceOrderStatus.SCHEDULED);
    return new InvalidServiceOrderStatusError(current, ServiceOrderStatus.SCHEDULED);
  }
}
