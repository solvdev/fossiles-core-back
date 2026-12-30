package com.fossiles.fossilescorebackend.application.util;

import com.fossiles.fossilescorebackend.application.util.ProductionOrderStopCalculator.Bucket;
import com.fossiles.fossilescorebackend.application.util.ProductionOrderStopCalculator.Freeable;
import com.fossiles.fossilescorebackend.application.util.ProductionOrderStopCalculator.StopException;
import com.fossiles.fossilescorebackend.application.util.ProductionOrderStopCalculator.Take;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProductionOrderStopCalculatorTest {

    private static Map<String, Integer> sizes(Object... pairs) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], (Integer) pairs[i + 1]);
        }
        return out;
    }

    @Test
    @DisplayName("el mínimo que sigue es lo mayor entre recibido, empezado y comprometido, sin pasar de lo pedido")
    void minimo() {
        assertEquals(8, ProductionOrderStopCalculator.minimumToKeep(20, 5, 8, 0));
        assertEquals(12, ProductionOrderStopCalculator.minimumToKeep(20, 5, 8, 12));
        assertEquals(20, ProductionOrderStopCalculator.minimumToKeep(20, 25, 0, 0));
        assertEquals(0, ProductionOrderStopCalculator.minimumToKeep(20, 0, 0, 0));
    }

    @Test
    @DisplayName("sin tallas: se para lo pedido menos lo que sigue")
    void pararSinTallas() {
        assertEquals(sizes("", 12),
                ProductionOrderStopCalculator.stopped(sizes("", 20), sizes("", 8), 8, "B-1"));
        assertEquals(sizes("", 20),
                ProductionOrderStopCalculator.stopped(sizes("", 20), sizes("", 0), 0, "B-1"));
    }

    @Test
    @DisplayName("si sigue todo no hay nada que parar, aunque el mínimo sea alto")
    void sinCambio() {
        assertTrue(ProductionOrderStopCalculator.stopped(sizes("", 20), sizes("", 20), 20, "B-1").isEmpty());
        assertTrue(ProductionOrderStopCalculator.stopped(sizes("", 20), null, 20, "B-1").isEmpty());
    }

    @Test
    @DisplayName("no deja bajar del mínimo ni seguir más de lo pedido")
    void limites() {
        assertThrows(StopException.class,
                () -> ProductionOrderStopCalculator.stopped(sizes("", 20), sizes("", 7), 8, "B-1"));
        assertThrows(StopException.class,
                () -> ProductionOrderStopCalculator.stopped(sizes("", 20), sizes("", 21), 0, "B-1"));
        assertThrows(StopException.class,
                () -> ProductionOrderStopCalculator.stopped(sizes("", 20), sizes("", -1), 0, "B-1"));
    }

    @Test
    @DisplayName("con tallas: cada talla baja por separado y la que no viene se queda completa")
    void pararConTallas() {
        Map<String, Integer> stopped = ProductionOrderStopCalculator.stopped(
                sizes("32", 5, "34", 10, "36", 4), sizes("34", 3, "36", 0), 6, "CINCHO");
        assertEquals(sizes("34", 7, "36", 4), stopped);
        assertThrows(StopException.class, () -> ProductionOrderStopCalculator.stopped(
                sizes("32", 5, "34", 10), sizes("40", 1), 0, "CINCHO"));
        // El mínimo es del total de la línea: 5 + 3 = 8 no alcanza para 9.
        assertThrows(StopException.class, () -> ProductionOrderStopCalculator.stopped(
                sizes("32", 5, "34", 10), sizes("34", 3), 9, "CINCHO"));
    }

    @Test
    @DisplayName("lo que sigue parado es lo parado menos lo reanudado")
    void pendiente() {
        assertEquals(sizes("34", 4),
                ProductionOrderStopCalculator.pending(sizes("34", 7, "36", 4), sizes("34", 3, "36", 4)));
        assertEquals(sizes("", 12), ProductionOrderStopCalculator.pending(sizes("", 12), null));
    }

    @Test
    @DisplayName("al reanudar se toma primero del parado más viejo")
    void reanudar() {
        List<Bucket> buckets = List.of(new Bucket(1L, sizes("", 5)), new Bucket(2L, sizes("", 10)));
        List<Take> takes = ProductionOrderStopCalculator.allocateResume(buckets, sizes("", 8), "B-1");
        assertEquals(List.of(new Take(1L, sizes("", 5)), new Take(2L, sizes("", 3))), takes);
        assertThrows(StopException.class,
                () -> ProductionOrderStopCalculator.allocateResume(buckets, sizes("", 16), "B-1"));
        assertThrows(StopException.class,
                () -> ProductionOrderStopCalculator.allocateResume(buckets, sizes("34", 1), "B-1"));
    }

    @Test
    @DisplayName("de las tareas pendientes se suelta solo lo que sobra, empezando por las últimas")
    void soltarTareas() {
        List<Freeable> pendientes = List.of(new Freeable(10L, 6), new Freeable(11L, 4));
        // 5 empezadas + 10 pendientes = 15 asignadas; siguen 8 → sobran 7: 4 de la última y 3 de la anterior.
        Map<Long, Integer> cuts = ProductionOrderStopCalculator.freeFromPendingTasks(pendientes, 15, 8);
        assertEquals(Map.of(11L, 4, 10L, 3), cuts);
        // Lo asignado ya cabe en lo que sigue: no se toca ninguna tarea.
        assertTrue(ProductionOrderStopCalculator.freeFromPendingTasks(pendientes, 15, 15).isEmpty());
        assertTrue(ProductionOrderStopCalculator.freeFromPendingTasks(pendientes, 10, 12).isEmpty());
    }
}
