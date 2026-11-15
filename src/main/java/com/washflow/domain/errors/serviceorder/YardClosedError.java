package com.washflow.domain.errors.serviceorder;

import com.washflow.domain.errors.common.ConflictError;

/** Cars are received only while the lava-jato is open (Manaus time). */
public class YardClosedError extends ConflictError {

  public YardClosedError(int openingHour, int closingHour, boolean openOnSunday) {
    super(
        "YARD_CLOSED",
        String.format(
            "O lava-jato está fechado agora (%s, das %02d:00 às %02d:00); receba o carro no"
                + " horário de funcionamento.",
            openOnSunday ? "todos os dias" : "segunda a sábado", openingHour, closingHour));
  }
}
