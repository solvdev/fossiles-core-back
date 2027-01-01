package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LeatherInventoryEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.LeatherInventoryRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.TaskItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.TaskRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Disponibilidad de cuero (ft²) vs receta {@code product_variant_leather}.
 * Reserva en memoria durante un plan para que dos líneas no peleen el mismo stock.
 */
@Service
@RequiredArgsConstructor
public class LeatherRequirementService {

    private final LeatherRecipeCatalog recipeCatalog;
    private final LeatherInventoryRepository leatherInventoryRepository;
    private final TaskRepository taskRepository;
    private final TaskItemRepository taskItemRepository;

    /** Un cuero y los ft² que pide de él. */
    public record Part(Long materialId, BigDecimal qtyFt2) {}

    /**
     * Cuero que pide una línea: normalmente un solo cuero; un color combinado X/Y sin receta propia pide dos
     * (mitad y mitad). {@link #qtyFt2()} es el total de ft².
     */
    public record LeatherNeed(List<Part> parts, String reason) {
        public LeatherNeed {
            parts = parts == null ? List.of() : parts.stream()
                    .filter(p -> p != null && p.materialId() != null && p.qtyFt2() != null
                            && p.qtyFt2().compareTo(BigDecimal.ZERO) > 0)
                    .toList();
        }

        public static LeatherNeed ok(Long materialId, BigDecimal qty) {
            return new LeatherNeed(List.of(new Part(materialId, qty)), null);
        }

        public static LeatherNeed ok(List<Part> parts) {
            return new LeatherNeed(parts, null);
        }

        public static LeatherNeed blocked(String reason) {
            return new LeatherNeed(List.of(), reason);
        }

        public boolean blocked() {
            return reason != null;
        }

        public boolean noneRequired() {
            return reason == null && parts.isEmpty();
        }

        /** El cuero si la receta es de uno solo; null si no pide cuero o si pide dos (combinado). */
        public Long materialId() {
            return parts.size() == 1 ? parts.get(0).materialId() : null;
        }

        /** Total de ft² entre todos los cueros. */
        public BigDecimal qtyFt2() {
            return parts.stream().map(Part::qtyFt2).reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        public boolean usesMaterial(Long materialId) {
            return materialId != null && parts.stream().anyMatch(p -> materialId.equals(p.materialId()));
        }

        /** ft² de ese cuero (0 si no lo usa). */
        public BigDecimal qtyOf(Long materialId) {
            return parts.stream().filter(p -> Objects.equals(p.materialId(), materialId))
                    .map(Part::qtyFt2).reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        /** Suma cada cuero a la reserva del plan. */
        public void reserveInto(Map<Long, BigDecimal> reserved) {
            for (Part p : parts) {
                reserved.merge(p.materialId(), p.qtyFt2(), BigDecimal::add);
            }
        }

        /** Devuelve a la reserva lo que {@link #reserveInto} sumó. */
        public void releaseFrom(Map<Long, BigDecimal> reserved) {
            for (Part p : parts) {
                reserved.merge(p.materialId(), p.qtyFt2().negate(), BigDecimal::add);
            }
        }
    }

    public LeatherNeed resolveNeed(ProductEntity product, Long colorId, int quantity) {
        if (product == null || quantity <= 0) {
            return LeatherNeed.ok(null, BigDecimal.ZERO);
        }
        Optional<LeatherRecipeCatalog.LeatherRecipe> mapping = resolveMapping(product.getId(), colorId);
        if (mapping.isEmpty()) {
            return LeatherNeed.blocked("Sin receta de cuero (product_variant_leather) para "
                    + product.getCode());
        }
        return LeatherNeed.ok(parts(mapping.get(), BigDecimal.valueOf(quantity), true));
    }

    /** Receta de una pieza sin redondear (reportes que multiplican después). Mismo criterio que {@link #resolveNeed}. */
    public LeatherNeed resolvePerUnit(ProductEntity product, Long colorId) {
        if (product == null) {
            return LeatherNeed.ok(null, BigDecimal.ZERO);
        }
        Optional<LeatherRecipeCatalog.LeatherRecipe> mapping = resolveMapping(product.getId(), colorId);
        if (mapping.isEmpty()) {
            return LeatherNeed.blocked("Sin receta de cuero (product_variant_leather) para "
                    + product.getCode());
        }
        return LeatherNeed.ok(parts(mapping.get(), BigDecimal.ONE, false));
    }

    public Map<Long, BigDecimal> committedFt2ByMaterial() {
        Map<Long, BigDecimal> committed = new HashMap<>();
        List<TaskEntity> active = taskRepository.findPendingAndInProgressOrdered();
        List<Long> taskIds = active.stream()
                .filter(task -> task != null && task.getId() != null)
                .filter(task -> !Boolean.TRUE.equals(task.getLeatherDelivered()))
                .map(TaskEntity::getId)
                .distinct()
                .toList();
        if (taskIds.isEmpty()) {
            return committed;
        }
        // Una sola consulta para todas las tareas (antes una por tarea).
        Map<Long, List<TaskItemEntity>> itemsByTask = taskItemRepository.findByTaskIdIn(taskIds).stream()
                .filter(item -> item != null && item.getTaskId() != null)
                .collect(Collectors.groupingBy(TaskItemEntity::getTaskId));
        for (Long taskId : taskIds) {
            for (TaskItemEntity item : itemsByTask.getOrDefault(taskId, List.of())) {
                if (item == null || Boolean.TRUE.equals(item.getLeatherDelivered())) {
                    continue;
                }
                if (item.getProductId() == null || item.getQuantity() == null || item.getQuantity() <= 0) {
                    continue;
                }
                Optional<LeatherRecipeCatalog.LeatherRecipe> mapping =
                        resolveMapping(item.getProductId(), item.getColorId());
                if (mapping.isEmpty()) {
                    continue;
                }
                LeatherNeed.ok(parts(mapping.get(), BigDecimal.valueOf(item.getQuantity()), false))
                        .reserveInto(committed);
            }
        }
        return committed;
    }

    public boolean canCover(LeatherNeed need, Map<Long, BigDecimal> reservedThisRun) {
        if (need == null || need.noneRequired()) {
            return true;
        }
        if (need.blocked()) {
            return false;
        }
        return firstShortPart(need, reservedThisRun) == null;
    }

    public String shortageMessage(LeatherNeed need, Map<Long, BigDecimal> reservedThisRun) {
        if (need.blocked()) {
            return need.reason();
        }
        Part shortPart = firstShortPart(need, reservedThisRun);
        Part part = shortPart != null ? shortPart : need.parts().get(0);
        BigDecimal free = available(part.materialId())
                .subtract(reservedThisRun.getOrDefault(part.materialId(), BigDecimal.ZERO));
        return "Cuero insuficiente: se necesitan " + part.qtyFt2()
                + " ft² y hay " + free.max(BigDecimal.ZERO) + " ft² disponibles.";
    }

    private Part firstShortPart(LeatherNeed need, Map<Long, BigDecimal> reservedThisRun) {
        for (Part part : need.parts()) {
            BigDecimal reserved = reservedThisRun.getOrDefault(part.materialId(), BigDecimal.ZERO);
            if (available(part.materialId()).subtract(reserved).compareTo(part.qtyFt2()) < 0) {
                return part;
            }
        }
        return null;
    }

    private BigDecimal available(Long materialId) {
        return leatherInventoryRepository.findByMaterialId(materialId)
                .map(LeatherInventoryEntity::getQuantityAvailable)
                .orElse(BigDecimal.ZERO);
    }

    /** Cada cuero de la receta por {@code multiplier} piezas; con {@code round}, a 3 decimales. */
    private static List<Part> parts(LeatherRecipeCatalog.LeatherRecipe recipe, BigDecimal multiplier, boolean round) {
        List<Part> out = new ArrayList<>();
        for (LeatherRecipeCatalog.Portion portion : recipe.portions()) {
            BigDecimal perUnit = portion.qtyPerUnit() != null ? portion.qtyPerUnit() : BigDecimal.ONE;
            BigDecimal qty = perUnit.multiply(multiplier);
            out.add(new Part(portion.leatherMaterialId(), round ? qty.setScale(3, RoundingMode.HALF_UP) : qty));
        }
        return out;
    }

    /** Receta guardada o derivada; ver {@link LeatherRecipeCatalog}. */
    private Optional<LeatherRecipeCatalog.LeatherRecipe> resolveMapping(Long productId, Long colorId) {
        return recipeCatalog.resolve(productId, colorId);
    }
}
