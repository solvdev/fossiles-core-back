package com.fossiles.fossilescorebackend.application.util;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Cálculo de la orden sugerida a partir del historial de ventas de un mes: lo que se vendió ese mes (ajustado
 * por el crecimiento esperado) menos lo que ya hay en bodega, en kioscos y en producción. Sin estado ni base
 * de datos, para poder probarlo solo.
 */
public final class SalesHistoryOrderCalculator {

    /** Hasta este acumulado de la venta el producto es A; hasta el siguiente, B; el resto, C. */
    static final BigDecimal SHARE_A = new BigDecimal("0.80");
    static final BigDecimal SHARE_B = new BigDecimal("0.95");
    /** La venta reciente se considera distinta del historial a partir de esta diferencia. */
    static final BigDecimal TREND_TOLERANCE = new BigDecimal("0.20");

    private SalesHistoryOrderCalculator() {
    }

    public record Input(int historySold, BigDecimal recentMonthly, int warehouseStock, int kioskStock,
                        int inProduction) {
    }

    /**
     * {@code coverageMonths}: cuántos meses de venta debe cubrir la existencia (1 = solo el mes; 2 = cerrar el mes
     * con otro mes de venta todavía en bodega y kioscos).
     */
    public record Options(BigDecimal growthPercent, BigDecimal coverageMonths, boolean useRecentWhenHigher,
                          boolean countKioskStock) {
    }

    public enum Trend { SUBE, BAJA, IGUAL, NUEVO, SIN_VENTA_RECIENTE }

    /** {@code basis}: de dónde salió la demanda, HISTORIAL o RECIENTE. */
    public record Plan(int demand, int available, int suggested, String basis, Trend trend) {
    }

    public static Plan plan(Input in, Options options) {
        BigDecimal growth = options.growthPercent() == null ? BigDecimal.ZERO : options.growthPercent();
        BigDecimal coverage = options.coverageMonths() == null || options.coverageMonths().signum() <= 0
                ? BigDecimal.ONE
                : options.coverageMonths();
        BigDecimal factor = BigDecimal.ONE.add(growth.movePointLeft(2)).multiply(coverage);
        int fromHistory = new BigDecimal(Math.max(0, in.historySold())).multiply(factor)
                .setScale(0, RoundingMode.CEILING).intValue();
        fromHistory = Math.max(0, fromHistory);
        BigDecimal recent = in.recentMonthly() == null ? BigDecimal.ZERO : in.recentMonthly().max(BigDecimal.ZERO);
        int fromRecent = recent.multiply(coverage).setScale(0, RoundingMode.CEILING).intValue();

        int demand = fromHistory;
        String basis = "HISTORIAL";
        if (options.useRecentWhenHigher() && fromRecent > fromHistory) {
            demand = fromRecent;
            basis = "RECIENTE";
        }
        int available = Math.max(0, in.warehouseStock()) + Math.max(0, in.inProduction())
                + (options.countKioskStock() ? Math.max(0, in.kioskStock()) : 0);
        int suggested = Math.max(0, demand - available);
        return new Plan(demand, available, suggested, basis, trend(in.historySold(), recent));
    }

    static Trend trend(int historySold, BigDecimal recentMonthly) {
        if (historySold <= 0) {
            return recentMonthly.signum() > 0 ? Trend.NUEVO : Trend.SIN_VENTA_RECIENTE;
        }
        if (recentMonthly.signum() <= 0) {
            return Trend.SIN_VENTA_RECIENTE;
        }
        BigDecimal history = new BigDecimal(historySold);
        BigDecimal change = recentMonthly.subtract(history).divide(history, 4, RoundingMode.HALF_UP);
        if (change.compareTo(TREND_TOLERANCE) > 0) {
            return Trend.SUBE;
        }
        if (change.compareTo(TREND_TOLERANCE.negate()) < 0) {
            return Trend.BAJA;
        }
        return Trend.IGUAL;
    }

    /**
     * Clasificación A/B/C por unidades: A son los que juntos hacen el 80% de la venta, B hasta el 95% y C el resto.
     * Devuelve una letra por posición de {@code units}; lo que no vendió es C.
     */
    public static String[] abc(List<Integer> units) {
        String[] out = new String[units.size()];
        long total = units.stream().mapToLong(u -> Math.max(0, u)).sum();
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < units.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.comparingInt((Integer i) -> units.get(i)).reversed());
        long running = 0;
        for (int index : order) {
            int value = Math.max(0, units.get(index));
            if (total == 0 || value == 0) {
                out[index] = "C";
                continue;
            }
            BigDecimal shareBefore = new BigDecimal(running).divide(new BigDecimal(total), 6, RoundingMode.HALF_UP);
            out[index] = shareBefore.compareTo(SHARE_A) < 0 ? "A" : shareBefore.compareTo(SHARE_B) < 0 ? "B" : "C";
            running += value;
        }
        return out;
    }

    /** Venta de {@code days} días llevada a un mes de 30 para compararla con el historial mensual. */
    public static BigDecimal toMonthly(BigDecimal sold, int days) {
        if (sold == null || days <= 0) {
            return BigDecimal.ZERO;
        }
        return sold.multiply(new BigDecimal(30)).divide(new BigDecimal(days), 2, RoundingMode.HALF_UP);
    }
}
