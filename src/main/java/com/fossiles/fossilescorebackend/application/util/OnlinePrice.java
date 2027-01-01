package com.fossiles.fossilescorebackend.application.util;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Precios de venta en línea y de la página: siempre en quetzales enteros, redondeados hacia arriba (Q 760.50 → Q 761.00).
 * Los kioscos no usan esto: su POS sigue cobrando con centavos.
 */
public final class OnlinePrice {

    private OnlinePrice() {
    }

    /** Sin centavos y hacia arriba; null se queda null. Nunca baja un precio. */
    public static BigDecimal up(BigDecimal price) {
        if (price == null) {
            return null;
        }
        // Primero a centavos: un 845.0000001 por una división no debe volverse 846.
        return price.setScale(2, RoundingMode.HALF_UP).setScale(0, RoundingMode.CEILING).setScale(2, RoundingMode.UNNECESSARY);
    }
}
