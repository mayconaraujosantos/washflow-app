package com.washflow.data.usecases.serviceorder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.washflow.data.protocols.db.serviceorder.LoadServiceOrderByIdRepository;
import com.washflow.data.protocols.db.serviceorder.UpdateServiceOrderStatusRepository;
import com.washflow.data.usecases.shared.SchedulingRules;
import com.washflow.domain.entities.serviceorder.ServiceOrder;
import com.washflow.domain.entities.serviceorder.ServiceOrderStatus;
import com.washflow.domain.errors.serviceorder.InvalidServiceOrderStatusError;
import com.washflow.domain.errors.serviceorder.ServiceOrderNotForTodayError;
import com.washflow.domain.errors.serviceorder.ServiceOrderNotFoundError;
import com.washflow.domain.errors.serviceorder.WasherNotAssignableError;
import com.washflow.domain.errors.serviceorder.YardClosedError;
import com.washflow.domain.usecases.serviceorder.AssignWasher;
import com.washflow.domain.usecases.serviceorder.CheckInServiceOrder;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Same payoff as {@code DbScheduleServiceOrderTest}: exercised here with plain Mockito doubles, no
 * Postgres/JDBI/Testcontainers involved at all.
 */
@ExtendWith(MockitoExtension.class)
class DbCheckInServiceOrderTest {

  @Mock private LoadServiceOrderByIdRepository loadServiceOrderByIdRepository;
  @Mock private UpdateServiceOrderStatusRepository updateServiceOrderStatusRepository;
  @Mock private AssignWasher assignWasher;

  // Monday 2026-11-16, 10:00 in Manaus (UTC-4); the test shop opens 08:00-18:00, Monday-Saturday.
  private static final Instant MONDAY_10_AM_MANAUS = Instant.parse("2026-11-16T14:00:00Z");

  private DbCheckInServiceOrder sut;
  private CheckInServiceOrder.Params params;
  private ServiceOrder scheduledServiceOrder;

  @BeforeEach
  void setUp() {
    sut = sutAt(MONDAY_10_AM_MANAUS);

    UUID serviceOrderId = UUID.randomUUID();
    params = new CheckInServiceOrder.Params(serviceOrderId);
    Instant now = MONDAY_10_AM_MANAUS;
    scheduledServiceOrder =
        new ServiceOrder(
            serviceOrderId,
            UUID.randomUUID(),
            1,
            null,
            ServiceOrderStatus.SCHEDULED,
            now,
            now,
            now);
  }

  @Test
  void movesToWaitingInYardWhenServiceOrderIsScheduled() throws Exception {
    when(loadServiceOrderByIdRepository.loadById(params.serviceOrderId()))
        .thenReturn(Optional.of(scheduledServiceOrder));
    ServiceOrder waitingServiceOrder =
        new ServiceOrder(
            scheduledServiceOrder.id(),
            scheduledServiceOrder.vehicleId(),
            scheduledServiceOrder.servicePriceId(),
            null,
            ServiceOrderStatus.WAITING_IN_YARD,
            scheduledServiceOrder.scheduledAt(),
            scheduledServiceOrder.createdAt(),
            Instant.now());
    when(updateServiceOrderStatusRepository.updateStatus(
            params.serviceOrderId(),
            ServiceOrderStatus.SCHEDULED,
            ServiceOrderStatus.WAITING_IN_YARD,
            null))
        .thenReturn(Optional.of(waitingServiceOrder));

    ServiceOrder result = sut.checkIn(params);

    assertEquals(ServiceOrderStatus.WAITING_IN_YARD, result.status());
    verify(updateServiceOrderStatusRepository)
        .updateStatus(
            params.serviceOrderId(),
            ServiceOrderStatus.SCHEDULED,
            ServiceOrderStatus.WAITING_IN_YARD,
            null);
  }

  @Test
  void throwsServiceOrderNotFoundWhenServiceOrderDoesNotExist() {
    when(loadServiceOrderByIdRepository.loadById(params.serviceOrderId()))
        .thenReturn(Optional.empty());

    assertThrows(ServiceOrderNotFoundError.class, () -> sut.checkIn(params));
    verifyNoInteractions(updateServiceOrderStatusRepository);
  }

  @Test
  void throwsInvalidServiceOrderStatusWhenNotScheduled() {
    ServiceOrder alreadyWaiting =
        new ServiceOrder(
            scheduledServiceOrder.id(),
            scheduledServiceOrder.vehicleId(),
            scheduledServiceOrder.servicePriceId(),
            null,
            ServiceOrderStatus.WAITING_IN_YARD,
            scheduledServiceOrder.scheduledAt(),
            scheduledServiceOrder.createdAt(),
            scheduledServiceOrder.updatedAt());
    when(loadServiceOrderByIdRepository.loadById(params.serviceOrderId()))
        .thenReturn(Optional.of(alreadyWaiting));

    assertThrows(InvalidServiceOrderStatusError.class, () -> sut.checkIn(params));
    verifyNoInteractions(updateServiceOrderStatusRepository);
  }

  @Test
  void reservesTheChosenWasherBeforeTheCarEnters() {
    UUID washer = UUID.randomUUID();
    org.mockito.Mockito.when(loadServiceOrderByIdRepository.loadById(params.serviceOrderId()))
        .thenReturn(java.util.Optional.of(scheduledServiceOrder));
    org.mockito.Mockito.when(
            updateServiceOrderStatusRepository.updateStatus(
                params.serviceOrderId(),
                ServiceOrderStatus.SCHEDULED,
                ServiceOrderStatus.WAITING_IN_YARD,
                null))
        .thenReturn(java.util.Optional.of(scheduledServiceOrder));

    sut.checkIn(new CheckInServiceOrder.Params(params.serviceOrderId(), washer));

    org.mockito.InOrder order =
        org.mockito.Mockito.inOrder(assignWasher, updateServiceOrderStatusRepository);
    order.verify(assignWasher).assign(new AssignWasher.Params(params.serviceOrderId(), washer));
    order
        .verify(updateServiceOrderStatusRepository)
        .updateStatus(
            params.serviceOrderId(),
            ServiceOrderStatus.SCHEDULED,
            ServiceOrderStatus.WAITING_IN_YARD,
            null);
  }

  @Test
  void anInvalidWasherKeepsTheCarOutOfTheYard() {
    UUID washer = UUID.randomUUID();
    org.mockito.Mockito.when(loadServiceOrderByIdRepository.loadById(params.serviceOrderId()))
        .thenReturn(java.util.Optional.of(scheduledServiceOrder));
    org.mockito.Mockito.when(
            assignWasher.assign(new AssignWasher.Params(params.serviceOrderId(), washer)))
        .thenThrow(new WasherNotAssignableError());

    org.junit.jupiter.api.Assertions.assertThrows(
        WasherNotAssignableError.class,
        () -> sut.checkIn(new CheckInServiceOrder.Params(params.serviceOrderId(), washer)));
    org.mockito.Mockito.verifyNoInteractions(updateServiceOrderStatusRepository);
  }

  @Test
  void refusesACarBookedForAnotherDay() {
    when(loadServiceOrderByIdRepository.loadById(params.serviceOrderId()))
        .thenReturn(Optional.of(scheduledServiceOrder));
    // The evening before (Sunday 15/11, 19:22 Manaus): the car would wait overnight.
    sut = sutAt(Instant.parse("2026-11-15T23:22:00Z"));

    ServiceOrderNotForTodayError error =
        assertThrows(ServiceOrderNotForTodayError.class, () -> sut.checkIn(params));

    assertEquals("SERVICE_ORDER_NOT_FOR_TODAY", error.code());
    assertTrue(error.getMessage().contains("16/11 às 10:00"), error.getMessage());
    verifyNoInteractions(updateServiceOrderStatusRepository, assignWasher);
  }

  @Test
  void refusesAfterClosingOnTheBookedDay() {
    when(loadServiceOrderByIdRepository.loadById(params.serviceOrderId()))
        .thenReturn(Optional.of(scheduledServiceOrder));
    sut = sutAt(Instant.parse("2026-11-16T22:00:00Z")); // 18:00 Manaus, closing time

    YardClosedError error = assertThrows(YardClosedError.class, () -> sut.checkIn(params));

    assertEquals("YARD_CLOSED", error.code());
    verifyNoInteractions(updateServiceOrderStatusRepository, assignWasher);
  }

  @Test
  void refusesOnASundayWhenTheShopIsClosedOnSundays() {
    Instant sundayNoon = Instant.parse("2026-11-15T16:00:00Z");
    ServiceOrder sundayOrder =
        new ServiceOrder(
            params.serviceOrderId(),
            UUID.randomUUID(),
            1,
            null,
            ServiceOrderStatus.SCHEDULED,
            sundayNoon,
            sundayNoon,
            sundayNoon);
    when(loadServiceOrderByIdRepository.loadById(params.serviceOrderId()))
        .thenReturn(Optional.of(sundayOrder));
    sut = sutAt(sundayNoon);

    assertThrows(YardClosedError.class, () -> sut.checkIn(params));
    verifyNoInteractions(updateServiceOrderStatusRepository);
  }

  private DbCheckInServiceOrder sutAt(Instant now) {
    return new DbCheckInServiceOrder(
        loadServiceOrderByIdRepository,
        updateServiceOrderStatusRepository,
        assignWasher,
        () -> new SchedulingRules.Hours(8, 18, false, 3),
        Clock.fixed(now, ZoneOffset.UTC));
  }
}
