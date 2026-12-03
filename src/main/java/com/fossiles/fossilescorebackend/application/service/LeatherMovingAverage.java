package com.fossiles.fossilescorebackend.application.service;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Promedio móvil ponderado del cuero. Se guarda a 6 decimales; el redondeo a quetzales es solo de pantalla.
 * Si no hay existencia ({@code qtyOnHand <= 0}) o todavía no hay promedio, el costo de lo que entra es el promedio nuevo.
 */
public final class LeatherMovingAverage {

    public static final int SCALE = 6;
    public static final RoundingMode ROUNDING = RoundingMode.HALF_UP;

    private LeatherMovingAverage() {
    }

    public static BigDecimal next(BigDecimal qtyOnHand, BigDecimal currentAvg, BigDecimal qtyIn, BigDecimal landedUnitCost) {
        BigDecimal landed = scale(landedUnitCost);
        if (qtyOnHand == null || qtyOnHand.signum() <= 0 || currentAvg == null) {
            return landed;
        }
        BigDecimal numerator = qtyOnHand.multiply(currentAvg).add(qtyIn.multiply(landed));
        return numerator.divide(qtyOnHand.add(qtyIn), SCALE, ROUNDING);
    }

    public static BigDecimal scale(BigDecimal value) {
        return value == null ? null : value.setScale(SCALE, ROUNDING);
    }
}
