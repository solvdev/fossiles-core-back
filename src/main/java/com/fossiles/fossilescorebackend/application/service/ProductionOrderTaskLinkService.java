package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.TaskItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.TaskRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Tareas que trabajan una orden: las que la llevan de encabezado y las «anfitrionas», de otra
 * orden, que cargan alguna de sus líneas. Armar el día mete cada OPL como extra en la tarea de
 * otra orden, así que mirar solo {@code task.production_order_id} las da por «sin tareas».
 */
@Service
@RequiredArgsConstructor
public class ProductionOrderTaskLinkService {

    private static final int CHUNK = 1000;

    private final TaskRepository taskRepository;
    private final TaskItemRepository taskItemRepository;

    @Transactional(readOnly = true)
    public List<TaskEntity> tasksOf(Long orderId) {
        if (orderId == null) {
            return List.of();
        }
        return tasksByOrder(List.of(orderId), List.of()).getOrDefault(orderId, List.of());
    }

    /**
     * Agrupa por orden las tareas ya cargadas ({@code known}, por encabezado) y les suma las
     * anfitrionas de {@code orderIds}. No repite una tarea dentro de la misma orden.
     */
    @Transactional(readOnly = true)
    public Map<Long, List<TaskEntity>> tasksByOrder(Collection<Long> orderIds, Collection<TaskEntity> known) {
        Map<Long, Map<Long, TaskEntity>> byOrder = new HashMap<>();
        Map<Long, TaskEntity> loaded = new HashMap<>();
        for (TaskEntity task : known) {
            loaded.put(task.getId(), task);
            if (task.getProductionOrderId() != null) {
                byOrder.computeIfAbsent(task.getProductionOrderId(), k -> new LinkedHashMap<>()).put(task.getId(), task);
            }
        }
        List<Long> ids = orderIds.stream().filter(Objects::nonNull).distinct().toList();
        List<Object[]> links = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += CHUNK) {
            List<Long> chunk = ids.subList(i, Math.min(i + CHUNK, ids.size()));
            if (known.isEmpty()) {
                taskRepository.findByProductionOrderIdIn(chunk).forEach(task -> {
                    loaded.put(task.getId(), task);
                    byOrder.computeIfAbsent(task.getProductionOrderId(), k -> new LinkedHashMap<>())
                            .put(task.getId(), task);
                });
            }
            links.addAll(taskItemRepository.findTaskLinksByProductionOrderIdIn(chunk));
        }
        Set<Long> missing = new HashSet<>();
        for (Object[] link : links) {
            if (!loaded.containsKey((Long) link[0])) {
                missing.add((Long) link[0]);
            }
        }
        List<Long> missingIds = new ArrayList<>(missing);
        for (int i = 0; i < missingIds.size(); i += CHUNK) {
            taskRepository.findAllById(missingIds.subList(i, Math.min(i + CHUNK, missingIds.size())))
                    .forEach(task -> loaded.put(task.getId(), task));
        }
        for (Object[] link : links) {
            TaskEntity task = loaded.get((Long) link[0]);
            if (task != null) {
                byOrder.computeIfAbsent((Long) link[1], k -> new LinkedHashMap<>()).put(task.getId(), task);
            }
        }
        Map<Long, List<TaskEntity>> result = new HashMap<>();
        byOrder.forEach((orderId, tasks) -> result.put(orderId, new ArrayList<>(tasks.values())));
        return result;
    }
}
