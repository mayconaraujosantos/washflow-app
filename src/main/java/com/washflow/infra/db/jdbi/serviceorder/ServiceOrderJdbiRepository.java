package com.washflow.infra.db.jdbi.serviceorder;

import com.washflow.data.protocols.db.serviceorder.AssignWasherRepository;
import com.washflow.data.protocols.db.serviceorder.CancelNoShowsRepository;
import com.washflow.data.protocols.db.serviceorder.CancelServiceOrderRepository;
import com.washflow.data.protocols.db.serviceorder.CreateServiceOrderRepository;
import com.washflow.data.protocols.db.serviceorder.FinalizeServiceOrderRepository;
import com.washflow.data.protocols.db.serviceorder.LoadServiceOrderByIdRepository;
import com.washflow.data.protocols.db.serviceorder.LoadServiceOrdersByCustomerIdRepository;
import com.washflow.data.protocols.db.serviceorder.PauseServiceOrderRepository;
import com.washflow.data.protocols.db.serviceorder.RefundServiceOrderRepository;
import com.washflow.data.protocols.db.serviceorder.ResumeServiceOrderRepository;
import com.washflow.data.protocols.db.serviceorder.UpdateServiceOrderStatusRepository;
import com.washflow.domain.entities.serviceorder.ServiceOrder;
import com.washflow.domain.entities.serviceorder.ServiceOrderRefund;
import com.washflow.domain.entities.serviceorder.ServiceOrderStatus;
import com.washflow.domain.entities.serviceorder.ServicePayment;
import com.washflow.domain.entities.serviceorder.WasherCommission;
import com.washflow.domain.entities.shared.PaymentMethod;
import com.washflow.infra.db.jdbi.UniqueViolations;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

/**
 * The service order lifecycle: creation (with the hourly capacity lock), lookups and the
 * compare-and-set status transitions - start, complete, pause, resume, cancel, refund and finalize.
 */
public class ServiceOrderJdbiRepository
    implements CreateServiceOrderRepository,
        LoadServiceOrderByIdRepository,
        LoadServiceOrdersByCustomerIdRepository,
        UpdateServiceOrderStatusRepository,
        FinalizeServiceOrderRepository,
        PauseServiceOrderRepository,
        ResumeServiceOrderRepository,
        CancelServiceOrderRepository,
        CancelNoShowsRepository,
        RefundServiceOrderRepository,
        AssignWasherRepository {

  // The manager's reservation: before washing only, and atualizado_em stays (queue position).
  private static final String ASSIGN_WASHER_SQL =
      """
      UPDATE atendimentos SET lavador_id = CAST(:washerId AS UUID)
      WHERE id = :id AND estabelecimento_id = :tenant
        AND status IN ('AGENDADO', 'AGUARDANDO_PATIO')
      """;

  private static final String PAUSE_WASHING_UPDATE_SQL =
      """
      UPDATE atendimentos
      SET status = 'PAUSADA', atualizado_em = :now
      WHERE id = :id AND lavador_id = :washerId AND status = 'EM_LAVAGEM'
        AND estabelecimento_id = :tenant
      """;

  private static final String PAUSE_WASHING_INSERT_SQL =
      """
      INSERT INTO pausas_atendimento
        (id, atendimento_id, lavador_id, motivo, descricao, iniciada_em)
      VALUES (:id, :orderId, :washerId, :reason, :description, :startedAt)
      """;

  private static final String RESUME_WASHING_UPDATE_ATENDIMENTOS_SQL =
      """
      UPDATE atendimentos
      SET status = 'EM_LAVAGEM', atualizado_em = :now
      WHERE id = :id AND lavador_id = :washerId AND status = 'PAUSADA'
        AND estabelecimento_id = :tenant
      """;

  private static final String RESUME_WASHING_UPDATE_PAUSAS_SQL =
      """
      UPDATE pausas_atendimento
      SET retomada_em = :now
      WHERE atendimento_id = :id AND lavador_id = :washerId
        AND retomada_em IS NULL
      """;

  private static final String CANCEL_UPDATE_SQL =
      """
      UPDATE atendimentos
      SET status = 'CANCELADO', atualizado_em = :now, cancelado_em = :now,
          cancelado_por = :managerId, motivo_cancelamento = :reason,
          descricao_cancelamento = :description
      WHERE id = :id AND status IN ('AGENDADO', 'AGUARDANDO_PATIO')
        AND estabelecimento_id = :tenant
      """;

  // Every lava-jato at once (the job runs outside a request, so there is no tenant): the day of the
  // appointment, in Manaus, plus that lava-jato's closing hour. Nobody cancelled it by hand, so
  // cancelado_por stays NULL.
  private static final String CANCEL_NO_SHOWS_SQL =
      """
      UPDATE atendimentos a
      SET status = 'CANCELADO', atualizado_em = :now, cancelado_em = :now,
          motivo_cancelamento = 'NO_SHOW',
          descricao_cancelamento = 'Cancelado automaticamente: o carro não chegou até o fechamento'
      FROM estabelecimentos e
      WHERE e.id = a.estabelecimento_id
        AND a.status = 'AGENDADO'
        AND CAST(a.data_agendamento AT TIME ZONE 'America/Manaus' AS DATE)
              + make_interval(hours => e.hora_fechamento)
            <= CAST(:now AS TIMESTAMP WITH TIME ZONE) AT TIME ZONE 'America/Manaus'
      """;

  private static final String REFUND_UPDATE_SQL =
      """
      UPDATE atendimentos SET status = 'ESTORNADO', atualizado_em = :now
      WHERE id = :id AND status = 'FINALIZADO' AND estabelecimento_id = :tenant
      """;

  private static final String REFUND_SELECT_SQL =
      """
      SELECT p.valor, p.forma_pagamento,
             (SELECT COALESCE(SUM(c.valor), 0) FROM comissoes_lavador c
              WHERE c.atendimento_id = p.atendimento_id) AS commission
      FROM pagamentos p WHERE p.atendimento_id = :id
      """;

  private static final String REFUND_INSERT_SQL =
      """
      INSERT INTO estornos_atendimento
        (id, estabelecimento_id, atendimento_id, valor, forma_devolucao, motivo,
         descricao, comissao_estornada, criado_por, criado_em)
      VALUES (:id, :tenant, :orderId, :amount, :method, :reason, :description,
              :reversedCommission, :createdBy, :createdAt)
      """;

  private static final String FINALIZE_SALE_UPDATE_SQL =
      """
      UPDATE atendimentos
      SET status = 'FINALIZADO', atualizado_em = :updatedAt
      WHERE id = :id AND status = 'PRONTO' AND estabelecimento_id = :tenant
      """;

  private static final String FINALIZE_SALE_INSERT_PAGAMENTOS_SQL =
      """
      INSERT INTO pagamentos (id, atendimento_id, forma_pagamento, valor, recebido_em)
      VALUES (:id, :serviceOrderId, :method, :amount, :receivedAt)
      """;

  private static final String FINALIZE_SALE_INSERT_COMISSOES_LAVADOR_SQL =
      """
      INSERT INTO comissoes_lavador (id, atendimento_id, lavador_id, valor, criado_em)
      VALUES (:id, :serviceOrderId, :washerId, :amount, :creditedAt)
      """;

  private static final String UPDATED_AT = "updatedAt";
  private static final String WASHER_ID = "washerId";
  private static final String REASON = "reason";
  private static final String DESCRIPTION = "description";
  private static final String AMOUNT = "amount";

  private static final String STATUS = "status";

  private static final String INSERT_SQL =
      """
      INSERT INTO atendimentos
        (id, estabelecimento_id, veiculo_id, servico_preco_id, status, data_agendamento,
         criado_em, atualizado_em, previsao_entrega, observacoes)
      VALUES
        (:id, :tenant, :vehicleId, :servicePriceId, :status, :scheduledAt, :createdAt,
         :updatedAt, :expectedDeliveryAt, :notes)
      """;

  private static final String INSERT_SERVICE_SQL =
      """
      INSERT INTO atendimento_servicos (atendimento_id, servico_preco_id, ordem)
      VALUES (:orderId, :servicePriceId, :position)
      """;

  private static final String SELECT_SQL =
      ServiceOrderRows.SELECT_WITH_DETAILS
          + """
      WHERE a.id = :id AND a.estabelecimento_id = :tenant
      """;

  // lavador_id only changes when a washer is being assigned (DbStartServiceOrder) - every
  // other transition passes the vehicle's already-assigned washerId back in, so COALESCE
  // keeps the column as-is instead of overwriting it with null. "status = :expected" makes the
  // transition a compare-and-set: of two requests racing for the same order, only one updates.
  // A car reserved for a washer (lavador_id set while waiting) only moves on with that washer,
  // even if the manager re-assigned it between the start request's read and this write.
  private static final String UPDATE_STATUS_SQL =
      """
      UPDATE atendimentos
      SET status = :status,
          lavador_id = COALESCE(CAST(:washerId AS UUID), lavador_id),
          lavagem_iniciada_em = CASE
            WHEN :status = 'EM_LAVAGEM' AND lavagem_iniciada_em IS NULL THEN :updatedAt
            ELSE lavagem_iniciada_em
          END,
          lavagem_concluida_em = CASE
            WHEN :status = 'PRONTO' THEN :updatedAt
            ELSE lavagem_concluida_em
          END,
          atualizado_em = :updatedAt
      WHERE id = :id AND status = :expected AND estabelecimento_id = :tenant
        AND (lavador_id IS NULL OR CAST(:washerId AS UUID) IS NULL
             OR lavador_id = CAST(:washerId AS UUID))
      """;

  private static final String SELECT_BY_CUSTOMER_ID_SQL =
      ServiceOrderRows.SELECT_WITH_DETAILS
          + """
      WHERE v.cliente_id = :customerId AND a.estabelecimento_id = :tenant
      ORDER BY a.atualizado_em DESC
      """;

  // Transaction-scoped advisory lock keyed by lava-jato + slot start (see createWithinCapacity).
  private static final String SLOT_LOCK_SQL =
      "SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtextextended("
          + "CAST(:tenant AS TEXT) || '|' || :slotKey, 0))) AS slot_lock";

  private final Jdbi jdbi;

  public ServiceOrderJdbiRepository(Jdbi jdbi) {
    this.jdbi = jdbi;
  }

  @Override
  public ServiceOrder create(ServiceOrder serviceOrder) {
    UniqueViolations.translate(() -> jdbi.useTransaction(handle -> insert(handle, serviceOrder)));
    return serviceOrder;
  }

  @Override
  public Optional<ServiceOrder> createWithinCapacity(
      ServiceOrder serviceOrder, Instant slotStart, Instant slotEnd, int capacity) {
    return UniqueViolations.translate(
        () ->
            jdbi.inTransaction(
                handle -> {
                  // One lock per lava-jato and hour, held until commit: concurrent bookings of
                  // the same slot count and insert one at a time; other slots aren't blocked.
                  try (var query = handle.createQuery(SLOT_LOCK_SQL)) {
                    query.bind("slotKey", slotStart.toString()).mapTo(Integer.class).one();
                  }
                  int booked;
                  try (var query =
                      handle.createQuery(ServiceOrderRows.COUNT_SCHEDULED_BETWEEN_SQL)) {
                    booked =
                        query
                            .bind("start", slotStart)
                            .bind("end", slotEnd)
                            .mapTo(Integer.class)
                            .one();
                  }
                  if (booked >= capacity) {
                    return Optional.<ServiceOrder>empty();
                  }
                  insert(handle, serviceOrder);
                  return Optional.of(serviceOrder);
                }));
  }

  private static void insert(Handle handle, ServiceOrder serviceOrder) {
    handle
        .createUpdate(INSERT_SQL)
        .bind("id", serviceOrder.id())
        .bind("vehicleId", serviceOrder.vehicleId())
        .bind("servicePriceId", serviceOrder.servicePriceId())
        .bind(STATUS, serviceOrder.status().dbValue())
        .bind("scheduledAt", serviceOrder.scheduledAt())
        .bind("createdAt", serviceOrder.createdAt())
        .bind(UPDATED_AT, serviceOrder.updatedAt())
        .bind("expectedDeliveryAt", serviceOrder.expectedDeliveryAt())
        .bind("notes", serviceOrder.notes())
        .execute();
    for (int position = 0; position < serviceOrder.servicePriceIds().size(); position++) {
      try (var update = handle.createUpdate(INSERT_SERVICE_SQL)) {
        update
            .bind("orderId", serviceOrder.id())
            .bind("servicePriceId", serviceOrder.servicePriceIds().get(position))
            .bind("position", position)
            .execute();
      }
    }
  }

  @Override
  public Optional<ServiceOrder> loadById(UUID id) {
    return jdbi.withHandle(
        handle -> {
          try (var query = handle.createQuery(SELECT_SQL)) {
            return query.bind("id", id).map(ServiceOrderRows::map).findOne();
          }
        });
  }

  @Override
  public List<ServiceOrder> loadByCustomerId(UUID customerId) {
    return jdbi.withHandle(
        handle -> {
          try (var query = handle.createQuery(SELECT_BY_CUSTOMER_ID_SQL)) {
            return query.bind("customerId", customerId).map(ServiceOrderRows::map).list();
          }
        });
  }

  @Override
  public Optional<ServiceOrder> updateStatus(
      UUID id, ServiceOrderStatus expected, ServiceOrderStatus status, UUID washerId) {
    return UniqueViolations.translate(
        () ->
            jdbi.inTransaction(
                handle -> {
                  int updated =
                      handle
                          .createUpdate(UPDATE_STATUS_SQL)
                          .bind("id", id)
                          .bind("expected", expected.dbValue())
                          .bind(STATUS, status.dbValue())
                          .bind(WASHER_ID, washerId)
                          .bind(UPDATED_AT, Instant.now())
                          .execute();
                  if (updated != 1) {
                    return Optional.<ServiceOrder>empty();
                  }
                  try (var query = handle.createQuery(SELECT_SQL)) {
                    return Optional.of(query.bind("id", id).map(ServiceOrderRows::map).one());
                  }
                }));
  }

  @Override
  public boolean pause(UUID orderId, UUID washerId, String reason, String description) {
    return pauseWashing(orderId, washerId, reason, description);
  }

  public boolean pauseWashing(UUID orderId, UUID washerId, String reason, String description) {
    return jdbi.inTransaction(
        handle -> {
          Instant now = Instant.now();
          int updated =
              handle
                  .createUpdate(PAUSE_WASHING_UPDATE_SQL)
                  .bind("now", now)
                  .bind("id", orderId)
                  .bind(WASHER_ID, washerId)
                  .execute();
          if (updated != 1) {
            return false;
          }
          handle
              .createUpdate(PAUSE_WASHING_INSERT_SQL)
              .bind("id", UUID.randomUUID())
              .bind("orderId", orderId)
              .bind(WASHER_ID, washerId)
              .bind(REASON, reason)
              .bind(DESCRIPTION, description)
              .bind("startedAt", now)
              .execute();
          return true;
        });
  }

  @Override
  public boolean resume(UUID orderId, UUID washerId) {
    return resumeWashing(orderId, washerId);
  }

  public boolean resumeWashing(UUID orderId, UUID washerId) {
    return jdbi.inTransaction(
        handle -> {
          Instant now = Instant.now();
          int updated =
              handle
                  .createUpdate(RESUME_WASHING_UPDATE_ATENDIMENTOS_SQL)
                  .bind("now", now)
                  .bind("id", orderId)
                  .bind(WASHER_ID, washerId)
                  .execute();
          if (updated != 1) {
            return false;
          }
          int resumed =
              handle
                  .createUpdate(RESUME_WASHING_UPDATE_PAUSAS_SQL)
                  .bind("now", now)
                  .bind("id", orderId)
                  .bind(WASHER_ID, washerId)
                  .execute();
          if (resumed != 1) {
            throw new IllegalStateException("Active wash pause was not found");
          }
          return true;
        });
  }

  // Compare-and-set like every transition: only orders that never reached washing are cancelled,
  // so a manager racing a washer who just started the car gets a 409 instead of a lost wash.
  @Override
  public boolean cancel(UUID orderId, UUID managerId, String reason, String description) {
    return jdbi.withHandle(
            handle ->
                handle
                    .createUpdate(CANCEL_UPDATE_SQL)
                    .bind("now", Instant.now())
                    .bind("managerId", managerId)
                    .bind(REASON, reason)
                    .bind(DESCRIPTION, description)
                    .bind("id", orderId)
                    .execute())
        == 1;
  }

  @Override
  public int cancelNoShows(Instant now) {
    return jdbi.withHandle(
        handle -> handle.createUpdate(CANCEL_NO_SHOWS_SQL).bind("now", now).execute());
  }

  @Override
  public Optional<ServiceOrderRefund> refund(
      UUID orderId,
      UUID managerId,
      String reason,
      String description,
      PaymentMethod refundMethod,
      boolean reverseCommission) {
    return jdbi.inTransaction(
        handle -> {
          Instant now = Instant.now();
          int updated =
              handle.createUpdate(REFUND_UPDATE_SQL).bind("now", now).bind("id", orderId).execute();
          if (updated != 1) {
            return Optional.<ServiceOrderRefund>empty();
          }
          Map<String, Object> paid;
          try (var query = handle.createQuery(REFUND_SELECT_SQL)) {
            paid = query.bind("id", orderId).mapToMap().one();
          }
          ServiceOrderRefund refund =
              new ServiceOrderRefund(
                  UUID.randomUUID(),
                  orderId,
                  (BigDecimal) paid.get("valor"),
                  refundMethod != null
                      ? refundMethod
                      : PaymentMethod.valueOf((String) paid.get("forma_pagamento")),
                  reason,
                  description,
                  reverseCommission
                      ? ((BigDecimal) paid.get("commission")).setScale(2)
                      : BigDecimal.ZERO.setScale(2),
                  managerId,
                  now);
          handle
              .createUpdate(REFUND_INSERT_SQL)
              .bind("id", refund.id())
              .bind("orderId", orderId)
              .bind(AMOUNT, refund.amount())
              .bind("method", refund.method().name())
              .bind(REASON, reason)
              .bind(DESCRIPTION, description)
              .bind("reversedCommission", refund.reversedCommission())
              .bind("createdBy", managerId)
              .bind("createdAt", now)
              .execute();
          return Optional.of(refund);
        });
  }

  @Override
  public Optional<ServiceOrder> finalizeSale(
      ServiceOrder serviceOrder, ServicePayment payment, WasherCommission commission) {
    return jdbi.inTransaction(
        handle -> {
          int updated =
              handle
                  .createUpdate(FINALIZE_SALE_UPDATE_SQL)
                  .bind(UPDATED_AT, payment.receivedAt())
                  .bind("id", serviceOrder.id())
                  .execute();
          if (updated != 1) {
            return Optional.<ServiceOrder>empty(); // finalized by a concurrent request
          }
          handle
              .createUpdate(FINALIZE_SALE_INSERT_PAGAMENTOS_SQL)
              .bind("id", payment.id())
              .bind("serviceOrderId", payment.serviceOrderId())
              .bind("method", payment.method().name())
              .bind(AMOUNT, payment.amount())
              .bind("receivedAt", payment.receivedAt())
              .execute();
          handle
              .createUpdate(FINALIZE_SALE_INSERT_COMISSOES_LAVADOR_SQL)
              .bind("id", commission.id())
              .bind("serviceOrderId", commission.serviceOrderId())
              .bind(WASHER_ID, commission.washerId())
              .bind(AMOUNT, commission.amount())
              .bind("creditedAt", commission.creditedAt())
              .execute();
          try (var query = handle.createQuery(SELECT_SQL)) {
            return Optional.of(
                query.bind("id", serviceOrder.id()).map(ServiceOrderRows::map).one());
          }
        });
  }

  @Override
  public boolean assignWasher(UUID serviceOrderId, UUID washerId) {
    return jdbi.withHandle(
            handle ->
                handle
                    .createUpdate(ASSIGN_WASHER_SQL)
                    .bind("id", serviceOrderId)
                    .bind("washerId", washerId == null ? null : washerId.toString())
                    .execute())
        > 0;
  }
}
