package com.fossiles.fossilescorebackend.application.util;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cuentas de «parar una orden y dejar un remanente». Todo va por talla; una línea sin tallas usa la talla
 * {@link #NO_SIZE}. No toca la base: recibe cantidades y devuelve cantidades.
 */
public final class ProductionOrderStopCalculator {

    /** Talla de las líneas que no llevan tallas. */
    public static final String NO_SIZE = "";

    private ProductionOrderStopCalculator() {
    }

    /** Cuando lo pedido no se puede aplicar; el mensaje ya está listo para mostrarse. */
    public static class StopException extends RuntimeException {
        public StopException(String message) {
            super(message);
        }
    }

    public static int total(Map<String, Integer> sizes) {
        if (sizes == null) {
            return 0;
        }
        int sum = 0;
        for (Integer v : sizes.values()) {
            sum += v == null ? 0 : Math.max(v, 0);
        }
        return sum;
    }

    /**
     * Lo mínimo que debe seguir en una línea: lo que ya entró a bodega o lo que ya se empezó a trabajar (lo
     * mayor de los dos, porque lo recibido salió de tareas ya empezadas), más lo comprometido en envíos.
     */
    public static int minimumToKeep(int ordered, int received, int started, int committedToShip) {
        int floor = Math.max(Math.max(received, started), committedToShip);
        return Math.min(Math.max(floor, 0), Math.max(ordered, 0));
    }

    /**
     * Lo que se para por talla = pedido − lo que sigue.
     *
     * @param ordered     pedido hoy por talla
     * @param keep        lo que sí sigue por talla; una talla que no viene se queda completa
     * @param minimumKeep mínimo que debe seguir en total (ver {@link #minimumToKeep})
     * @return solo las tallas que bajan, con cuánto se para (vacío si no cambia nada)
     */
    public static Map<String, Integer> stopped(Map<String, Integer> ordered, Map<String, Integer> keep,
                                               int minimumKeep, String label) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (keep != null) {
            for (String size : keep.keySet()) {
                if (!ordered.containsKey(size)) {
                    throw new StopException(label + ": la talla " + size + " no está en la orden.");
                }
            }
        }
        int keepTotal = 0;
        for (Map.Entry<String, Integer> e : ordered.entrySet()) {
            int have = e.getValue() == null ? 0 : Math.max(e.getValue(), 0);
            Integer asked = keep == null ? null : keep.get(e.getKey());
            int stays = asked == null ? have : asked;
            if (stays < 0) {
                throw new StopException(label + ": la cantidad que sigue no puede ser negativa.");
            }
            if (stays > have) {
                throw new StopException(label + ": no puede seguir más de lo pedido (" + have + ").");
            }
            keepTotal += stays;
            if (have - stays > 0) {
                out.put(e.getKey(), have - stays);
            }
        }
        if (!out.isEmpty() && keepTotal < minimumKeep) {
            throw new StopException(label + ": deben seguir al menos " + minimumKeep
                    + " porque ya están recibidas, empezadas o comprometidas en un envío.");
        }
        return out;
    }

    /** Lo que sigue parado por talla = parado − reanudado (sin las tallas en cero). */
    public static Map<String, Integer> pending(Map<String, Integer> stopped, Map<String, Integer> resumed) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (stopped == null) {
            return out;
        }
        for (Map.Entry<String, Integer> e : stopped.entrySet()) {
            int back = resumed == null ? 0 : resumed.getOrDefault(e.getKey(), 0);
            int left = (e.getValue() == null ? 0 : e.getValue()) - back;
            if (left > 0) {
                out.put(e.getKey(), left);
            }
        }
        return out;
    }

    /** Suma dos mapas por talla. */
    public static Map<String, Integer> add(Map<String, Integer> a, Map<String, Integer> b) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (a != null) {
            a.forEach((k, v) -> out.merge(k, v == null ? 0 : v, Integer::sum));
        }
        if (b != null) {
            b.forEach((k, v) -> out.merge(k, v == null ? 0 : v, Integer::sum));
        }
        return out;
    }

    /** Un registro de parado con lo que le queda por reanudar. */
    public record Bucket(long id, Map<String, Integer> pending) {
    }

    /** Lo que se toma de un registro al reanudar. */
    public record Take(long bucketId, Map<String, Integer> sizes) {
    }

    /**
     * Reparte lo que se reanuda entre los registros de parado de la línea, del más viejo al más nuevo.
     *
     * @param buckets registros de la línea en orden de antigüedad
     * @param resume  lo que se reanuda por talla
     */
    public static List<Take> allocateResume(List<Bucket> buckets, Map<String, Integer> resume, String label) {
        Map<Long, Map<String, Integer>> taken = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> e : resume.entrySet()) {
            int want = e.getValue() == null ? 0 : e.getValue();
            if (want < 0) {
                throw new StopException(label + ": la cantidad a reanudar no puede ser negativa.");
            }
            for (Bucket bucket : buckets) {
                if (want == 0) {
                    break;
                }
                int available = bucket.pending().getOrDefault(e.getKey(), 0);
                int take = Math.min(available, want);
                if (take > 0) {
                    taken.computeIfAbsent(bucket.id(), k -> new LinkedHashMap<>()).put(e.getKey(), take);
                    want -= take;
                }
            }
            if (want > 0) {
                throw new StopException(label + ": no hay tanto parado para reanudar"
                        + (e.getKey().isEmpty() ? "" : " en la talla " + e.getKey()) + ".");
            }
        }
        List<Take> out = new ArrayList<>();
        taken.forEach((id, sizes) -> out.add(new Take(id, sizes)));
        return out;
    }

    /** Una pieza de tarea que todavía no se empieza y por eso se puede soltar. */
    public record Freeable(long taskItemId, int quantity) {
    }

    /**
     * Cuánto quitar de cada pieza de tarea pendiente para que lo asignado no pase de lo que sigue. Suelta
     * primero las últimas de la lista.
     *
     * @param assigned total asignado a tareas no canceladas (empezadas + pendientes)
     * @param keep     lo que sigue en la línea
     * @return taskItemId → cuánto quitarle
     */
    public static Map<Long, Integer> freeFromPendingTasks(List<Freeable> freeable, int assigned, int keep) {
        Map<Long, Integer> out = new LinkedHashMap<>();
        int toFree = assigned - keep;
        for (int i = freeable.size() - 1; i >= 0 && toFree > 0; i--) {
            Freeable f = freeable.get(i);
            int take = Math.min(Math.max(f.quantity(), 0), toFree);
            if (take > 0) {
                out.put(f.taskItemId(), take);
                toFree -= take;
            }
        }
        return out;
    }
}
