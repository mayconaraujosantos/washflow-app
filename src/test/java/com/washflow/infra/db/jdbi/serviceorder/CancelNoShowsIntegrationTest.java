package com.washflow.infra.db.jdbi.serviceorder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.washflow.infra.db.jdbi.TestDatabase;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The test shop closes at 18:00 Manaus (UTC-4), so 22:00Z is closing time. */
class CancelNoShowsIntegrationTest {

  private static final UUID VEHICLE_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");

  private Jdbi jdbi;
  private ServiceOrderJdbiRepository repository;
  private UUID missedSaturday;
  private UUID mondayAfternoon;
  private UUID waitingInYard;

  @BeforeEach
  void setUp() {
    jdbi = TestDatabase.prepare();
    repository = new ServiceOrderJdbiRepository(jdbi);
    missedSaturday = insert("AGENDADO", Instant.parse("2026-11-14T18:00:00Z"));
    mondayAfternoon = insert("AGENDADO", Instant.parse("2026-11-16T20:00:00Z"));
    // Received in the yard: the car is here, never a no-show.
    waitingInYard = insert("AGUARDANDO_PATIO", Instant.parse("2026-11-14T15:00:00Z"));
  }

  @Test
  void cancelsOnlyAppointmentsWhoseDayAlreadyClosed() {
    int cancelled = repository.cancelNoShows(Instant.parse("2026-11-16T21:59:00Z"));

    assertEquals(1, cancelled);
    Map<String, Object> missed = row(missedSaturday);
    assertEquals("CANCELADO", missed.get("status"));
    assertEquals("NO_SHOW", missed.get("motivo_cancelamento"));
    assertNull(missed.get("cancelado_por"));
    assertEquals("AGENDADO", row(mondayAfternoon).get("status"));
    assertEquals("AGUARDANDO_PATIO", row(waitingInYard).get("status"));
  }

  @Test
  void cancelsTheSameDayAppointmentAtClosingTimeAndOnlyOnce() {
    assertEquals(2, repository.cancelNoShows(Instant.parse("2026-11-16T22:00:00Z")));
    assertEquals("CANCELADO", row(mondayAfternoon).get("status"));

    assertEquals(0, repository.cancelNoShows(Instant.parse("2026-11-16T22:05:00Z")));
  }

  private UUID insert(String status, Instant scheduledAt) {
    UUID id = UUID.randomUUID();
    jdbi.useHandle(
        handle ->
            handle
                .createUpdate(
                    """
                    INSERT INTO atendimentos (id, estabelecimento_id, veiculo_id,
                      servico_preco_id, status, data_agendamento, criado_em, atualizado_em)
                    VALUES (:id, :tenant, :vehicleId, 1, :status, :at, :at, :at)
                    """)
                .bind("id", id)
                .bind("vehicleId", VEHICLE_ID)
                .bind("status", status)
                .bind("at", scheduledAt)
                .execute());
    return id;
  }

  private Map<String, Object> row(UUID id) {
    return jdbi.withHandle(
        handle ->
            handle
                .createQuery(
                    "SELECT status, motivo_cancelamento, cancelado_por FROM atendimentos"
                        + " WHERE id = :id AND estabelecimento_id = :tenant")
                .bind("id", id)
                .mapToMap()
                .one());
  }
}
