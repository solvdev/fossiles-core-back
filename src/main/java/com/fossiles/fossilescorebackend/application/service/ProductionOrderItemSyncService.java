package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.request.ProductionOrderItemRequest;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ProductionOrderItemConflictException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ColorEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ColorRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.CinchoProductUtils;
import com.fossiles.fossilescorebackend.infrastructure.util.CinchoSizeKeys;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderWarehouseUnitRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.TaskItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.TaskRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Sincroniza las líneas de una orden sin borrarlas y volverlas a crear.
 * Una línea con id se actualiza en su sitio. Una línea sin id reutiliza la única
 * línea suelta con el mismo producto, color y marca que se va a guardar; si hay
 * más de una, entra como línea nueva. Lo que el request ya no trae se borra solo
 * si nadie lo cita. Una línea emparejada (por id o por ese respaldo) tampoco puede
 * cambiar producto, color o marca de MARCAS si está citada, ni bajar la cantidad
 * por debajo de lo ya asignado a tareas o recibido en bodega.
 * La tarea de entrega de materiales de cinchos ({@link TaskEntity#CINCHO_MATERIALS_TASK_NOTE}) no
 * es producción: no bloquea ni pone piso, aunque ya se hayan entregado materiales, y se ajusta a
 * las líneas al guardar.
 */
@Service
@RequiredArgsConstructor
public class ProductionOrderItemSyncService {

    private final ProductionOrderItemRepository itemRepository;
    private final TaskRepository taskRepository;
    private final TaskItemRepository taskItemRepository;
    private final ProductionOrderWarehouseUnitRepository warehouseUnitRepository;
    private final ProductRepository productRepository;
    private final ColorRepository colorRepository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** Motivo mínimo para poder bajar una línea por debajo de lo asignado o recibido. */
    public static final int MIN_REASON_LENGTH = 10;

    @Transactional(rollbackFor = Exception.class)
    public void sync(Long productionOrderId, String orderType, List<ProductionOrderItemRequest> requests)
            throws BusinessException {
        sync(productionOrderId, orderType, requests, null);
    }

    /**
     * Igual que {@link #sync(Long, String, List)}, pero con un {@code quantityChangeReason} justificado
     * (al menos {@value #MIN_REASON_LENGTH} caracteres) se permite bajar la cantidad de una línea por
     * debajo de lo ya asignado a tareas o recibido en bodega. Devuelve una descripción por cada línea
     * que quedó por debajo de ese piso, para dejar rastro en la orden.
     */
    @Transactional(rollbackFor = Exception.class)
    public List<String> sync(
            Long productionOrderId,
            String orderType,
            List<ProductionOrderItemRequest> requests,
            String quantityChangeReason) throws BusinessException {
        if (requests == null) {
            return List.of();
        }
        String reason = quantityChangeReason == null ? "" : quantityChangeReason.trim();
        boolean allowBelowFloor = !reason.isEmpty();
        if (allowBelowFloor && reason.length() < MIN_REASON_LENGTH) {
            throw new BusinessException("El motivo del ajuste de cantidad debe tener al menos "
                    + MIN_REASON_LENGTH + " caracteres.");
        }
        List<ProductionOrderItemEntity> existing = new ArrayList<>();
        List<ProductionOrderItemEntity> loaded = itemRepository.findByProductionOrderId(productionOrderId);
        if (loaded != null) {
            existing.addAll(loaded);
        }
        Map<Long, ProductionOrderItemEntity> byId = new HashMap<>();
        for (ProductionOrderItemEntity line : existing) {
            if (line.getId() != null) {
                byId.putIfAbsent(line.getId(), line);
            }
        }

        Map<ProductionOrderItemRequest, ProductionOrderItemEntity> matched = new IdentityHashMap<>();
        Set<Long> seenIds = new HashSet<>();
        for (ProductionOrderItemRequest request : requests) {
            if (request == null) {
                throw new BusinessException("La solicitud incluye una línea vacía.");
            }
            if (request.getId() == null) {
                continue;
            }
            if (!seenIds.add(request.getId())) {
                throw new BusinessException("La línea " + request.getId() + " está repetida en la solicitud.");
            }
            matched.put(request, requireOwnedLine(productionOrderId, request.getId(), byId, existing));
        }

        Set<Long> usedIds = new HashSet<>();
        for (ProductionOrderItemEntity line : matched.values()) {
            if (line.getId() != null) {
                usedIds.add(line.getId());
            }
        }
        for (ProductionOrderItemRequest request : requests) {
            if (request.getId() != null) {
                continue;
            }
            List<ProductionOrderItemEntity> candidates = new ArrayList<>();
            for (ProductionOrderItemEntity line : existing) {
                if (line.getId() != null && usedIds.contains(line.getId())) {
                    continue;
                }
                if (samePersistedKey(orderType, line, request)) {
                    candidates.add(line);
                }
            }
            if (candidates.size() == 1) {
                ProductionOrderItemEntity line = candidates.get(0);
                matched.put(request, line);
                if (line.getId() != null) {
                    usedIds.add(line.getId());
                }
            }
        }

        List<ProductionOrderItemEntity> toDelete = new ArrayList<>();
        for (ProductionOrderItemEntity line : existing) {
            if (line.getId() == null || !usedIds.contains(line.getId())) {
                toDelete.add(line);
            }
        }
        if (!toDelete.isEmpty()) {
            assertCanDelete(toDelete);
        }
        List<String> adjustments = assertMatchedLinesCanChange(orderType, matched, allowBelowFloor);

        List<ProductionOrderItemEntity> toSave = new ArrayList<>();
        for (ProductionOrderItemRequest request : requests) {
            ProductionOrderItemEntity line = matched.get(request);
            if (line == null) {
                toSave.add(newLine(productionOrderId, orderType, request));
            } else {
                apply(line, orderType, request);
                toSave.add(line);
            }
        }
        if (!toDelete.isEmpty()) {
            itemRepository.deleteAll(toDelete);
        }
        List<ProductionOrderItemEntity> saved = toSave;
        if (!toSave.isEmpty()) {
            List<ProductionOrderItemEntity> result = itemRepository.saveAll(toSave);
            if (result != null && !result.isEmpty()) {
                saved = result;
            }
        }
        syncCinchoMaterialsTask(productionOrderId, saved);
        return adjustments;
    }

    private ProductionOrderItemEntity requireOwnedLine(
            Long productionOrderId,
            Long itemId,
            Map<Long, ProductionOrderItemEntity> byId,
            List<ProductionOrderItemEntity> existing) throws BusinessException {
        ProductionOrderItemEntity line = byId.get(itemId);
        if (line != null) {
            return line;
        }
        line = itemRepository.findById(itemId).orElse(null);
        if (line == null) {
            throw new BusinessException("La línea " + itemId + " no existe.");
        }
        if (!productionOrderId.equals(line.getProductionOrderId())) {
            throw new BusinessException("La línea " + itemId + " no pertenece a esta orden de producción.");
        }
        byId.put(line.getId(), line);
        existing.add(line);
        return line;
    }

    private void assertCanDelete(List<ProductionOrderItemEntity> toDelete) {
        List<Long> ids = idsOf(toDelete);
        if (ids.isEmpty()) {
            return;
        }
        LineRefs refs = referencesOf(ids);
        List<ProductionOrderItemEntity> blocked = new ArrayList<>();
        for (ProductionOrderItemEntity line : toDelete) {
            if (refs.blocks(line.getId())) {
                blocked.add(line);
            }
        }
        if (blocked.isEmpty()) {
            return;
        }
        Map<Long, ProductEntity> products = loadProducts(blocked);
        Map<Long, ColorEntity> colors = loadColors(blocked);
        String message = blocked.stream()
                .map(line -> "No se puede quitar la línea " + lineLabel(line, products, colors)
                        + " " + refs.because(line.getId()) + ".")
                .collect(Collectors.joining(" "));
        throw new ProductionOrderItemConflictException(message);
    }

    /**
     * Revisa las líneas ya emparejadas, venga el match del id o del respaldo
     * producto + color + marca. No escribe: si algo no se puede, lanza antes.
     * Con {@code allowBelowFloor} (hay un motivo justificado) bajar la cantidad por debajo de lo
     * asignado o recibido ya no bloquea; devuelve esas líneas descritas como «B-7 / NEGRO: 10 → 7».
     * Cambiar producto, color o marca de una línea citada sigue bloqueado.
     */
    private List<String> assertMatchedLinesCanChange(
            String orderType,
            Map<ProductionOrderItemRequest, ProductionOrderItemEntity> matched,
            boolean allowBelowFloor) {
        List<String> adjustments = new ArrayList<>();
        List<Map.Entry<ProductionOrderItemRequest, ProductionOrderItemEntity>> identityChanges = new ArrayList<>();
        List<Long> matchedIds = new ArrayList<>();
        for (Map.Entry<ProductionOrderItemRequest, ProductionOrderItemEntity> entry : matched.entrySet()) {
            ProductionOrderItemEntity line = entry.getValue();
            if (line.getId() != null) {
                matchedIds.add(line.getId());
            }
            if (identityChanges(orderType, line, entry.getKey())) {
                identityChanges.add(entry);
            }
        }

        List<String> messages = new ArrayList<>();
        if (!identityChanges.isEmpty()) {
            LineRefs refs = referencesOf(identityChanges.stream().map(entry -> entry.getValue().getId()).toList());
            List<ProductionOrderItemEntity> blocked = new ArrayList<>();
            for (Map.Entry<ProductionOrderItemRequest, ProductionOrderItemEntity> entry : identityChanges) {
                if (refs.blocks(entry.getValue().getId())) {
                    blocked.add(entry.getValue());
                }
            }
            if (!blocked.isEmpty()) {
                Map<Long, ProductEntity> products = loadProducts(blocked);
                Map<Long, ColorEntity> colors = loadColors(blocked);
                for (ProductionOrderItemEntity line : blocked) {
                    messages.add("No se puede cambiar la línea " + lineLabel(line, products, colors)
                            + " " + refs.because(line.getId()) + ".");
                }
            }
        }

        if (!matchedIds.isEmpty()) {
            Map<Long, Integer> assigned = taskItemRepository.productionAssignedQuantityMap(matchedIds);
            if (assigned == null) {
                assigned = Map.of();
            }
            List<ProductionOrderItemEntity> tooLow = new ArrayList<>();
            Map<Long, Integer> minimumByLine = new HashMap<>();
            Map<Long, Integer> requestedByLine = new HashMap<>();
            for (Map.Entry<ProductionOrderItemRequest, ProductionOrderItemEntity> entry : matched.entrySet()) {
                Integer requested = entry.getKey().getQuantity();
                if (requested == null || entry.getValue().getId() == null) {
                    continue;
                }
                int minimum = quantityFloor(entry.getValue(), assigned.get(entry.getValue().getId()));
                if (requested < minimum) {
                    tooLow.add(entry.getValue());
                    minimumByLine.put(entry.getValue().getId(), minimum);
                    requestedByLine.put(entry.getValue().getId(), requested);
                }
            }
            if (!tooLow.isEmpty()) {
                Map<Long, ProductEntity> products = loadProducts(tooLow);
                Map<Long, ColorEntity> colors = loadColors(tooLow);
                for (ProductionOrderItemEntity line : tooLow) {
                    if (allowBelowFloor) {
                        adjustments.add(lineLabel(line, products, colors) + ": " + line.getQuantity()
                                + " → " + requestedByLine.get(line.getId())
                                + " (asignado/recibido " + minimumByLine.get(line.getId()) + ")");
                    } else {
                        messages.add("No se puede bajar la cantidad de la línea " + lineLabel(line, products, colors)
                                + " por debajo de " + minimumByLine.get(line.getId()) + ".");
                    }
                }
            }
        }

        if (!messages.isEmpty()) {
            throw new ProductionOrderItemConflictException(String.join(" ", messages));
        }
        return adjustments;
    }

    /** Máximo entre lo asignado a tareas de producción no canceladas y lo ya recibido en bodega. */
    private static int quantityFloor(ProductionOrderItemEntity line, Integer assigned) {
        int assignedQty = assigned == null ? 0 : assigned;
        int received = line.getWarehouseReceivedQty() == null ? 0 : line.getWarehouseReceivedQty();
        return Math.max(assignedQty, received);
    }

    private static boolean identityChanges(
            String orderType, ProductionOrderItemEntity line, ProductionOrderItemRequest request) {
        if (!Objects.equals(line.getProductId(), request.getProductId())
                || !Objects.equals(line.getColorId(), request.getColorId())) {
            return true;
        }
        return "MARCAS".equals(orderType)
                && !Objects.equals(storedBrand(orderType, line.getBrandName()), storedBrand(orderType, request.getBrandName()));
    }

    private LineRefs referencesOf(Collection<Long> ids) {
        List<Long> present = new ArrayList<>();
        for (Long id : ids) {
            if (id != null && !present.contains(id)) {
                present.add(id);
            }
        }
        if (present.isEmpty()) {
            return new LineRefs(Set.of(), Set.of());
        }
        Set<Long> tasks = idsOf(taskRepository.findNonCancelledItemIds(present));
        tasks.addAll(idsOf(taskItemRepository.findNonCancelledItemIds(present)));
        return new LineRefs(tasks, idsOf(warehouseUnitRepository.findReferencedItemIds(present)));
    }

    private static List<Long> idsOf(List<ProductionOrderItemEntity> lines) {
        List<Long> ids = new ArrayList<>();
        for (ProductionOrderItemEntity line : lines) {
            if (line.getId() != null) {
                ids.add(line.getId());
            }
        }
        return ids;
    }

    private record LineRefs(Set<Long> tasks, Set<Long> units) {
        boolean blocks(Long id) {
            return id != null && (tasks.contains(id) || units.contains(id));
        }

        String because(Long id) {
            boolean hasTasks = tasks.contains(id);
            boolean hasUnits = units.contains(id);
            if (hasTasks && hasUnits) {
                return "porque tiene tareas y unidades de bodega";
            }
            if (hasTasks) {
                return "porque tiene tareas";
            }
            return "porque tiene unidades de bodega";
        }
    }

    /**
     * Ajusta la tarea de entrega de materiales de una OP cincho a las líneas recién guardadas:
     * las líneas nuevas entran pendientes de materiales, las que aún no recibieron materiales toman
     * la cantidad, producto y color nuevos, y se quitan las de líneas que ya no existen (con lo que
     * tuvieran marcado). Las que ya recibieron materiales toman el producto y color nuevos pero
     * conservan la cantidad y la marca de entregado: son el registro de lo que salió de bodega.
     */
    private void syncCinchoMaterialsTask(Long productionOrderId, List<ProductionOrderItemEntity> lines) {
        TaskEntity task = openCinchoMaterialsTask(productionOrderId);
        if (task == null) {
            return;
        }
        List<TaskItemEntity> taskLines = new ArrayList<>();
        List<TaskItemEntity> loaded = taskItemRepository.findByTaskId(task.getId());
        if (loaded != null) {
            taskLines.addAll(loaded);
        }
        Map<Long, ProductionOrderItemEntity> linesById = new HashMap<>();
        for (ProductionOrderItemEntity line : lines) {
            if (line.getId() != null) {
                linesById.putIfAbsent(line.getId(), line);
            }
        }
        List<Long> taskLineIds = taskLines.stream()
                .map(TaskItemEntity::getProductionOrderItemId)
                .filter(Objects::nonNull)
                .toList();
        Set<Long> delivered = taskLineIds.isEmpty()
                ? new HashSet<>()
                : idsOf(taskItemRepository.findItemIdsWithDeliveredMaterials(taskLineIds));

        List<TaskItemEntity> toRemove = new ArrayList<>();
        List<TaskItemEntity> toSave = new ArrayList<>();
        Set<Long> covered = new HashSet<>();
        for (TaskItemEntity taskLine : taskLines) {
            Long lineId = taskLine.getProductionOrderItemId();
            ProductionOrderItemEntity line = lineId == null ? null : linesById.get(lineId);
            if (line == null) {
                if (lineId != null) {
                    toRemove.add(taskLine);
                }
                continue;
            }
            covered.add(lineId);
            if (delivered.contains(lineId)) {
                if (!Objects.equals(taskLine.getProductId(), line.getProductId())
                        || !Objects.equals(taskLine.getColorId(), line.getColorId())) {
                    fillIdentityFromLine(taskLine, line);
                    toSave.add(taskLine);
                }
                continue;
            }
            fillFromLine(taskLine, line);
            toSave.add(taskLine);
        }
        List<TaskItemEntity> added = new ArrayList<>();
        for (ProductionOrderItemEntity line : lines) {
            if (line.getId() == null || covered.contains(line.getId())) {
                continue;
            }
            TaskItemEntity taskLine = TaskItemEntity.builder()
                    .taskId(task.getId())
                    .productionOrderItemId(line.getId())
                    .estimatedHours(0.1)
                    .leatherDelivered(true)
                    .leatherDeliveredAt(GuatemalaDateTime.now())
                    .build();
            fillFromLine(taskLine, line);
            toSave.add(taskLine);
            added.add(taskLine);
            covered.add(line.getId());
        }
        if (toRemove.isEmpty() && toSave.isEmpty()) {
            return;
        }
        if (!toRemove.isEmpty()) {
            taskItemRepository.deleteAll(toRemove);
        }
        if (!toSave.isEmpty()) {
            taskItemRepository.saveAll(toSave);
        }
        List<TaskItemEntity> kept = new ArrayList<>(taskLines);
        kept.removeAll(toRemove);
        kept.addAll(added);
        task.setQuantity(kept.stream().map(TaskItemEntity::getQuantity).filter(Objects::nonNull)
                .mapToInt(Integer::intValue).sum());
        taskRepository.save(task);
    }

    /** La tarea de materiales cincho abierta de la orden (la más antigua si hubiera varias). */
    private TaskEntity openCinchoMaterialsTask(Long productionOrderId) {
        List<TaskEntity> tasks = taskRepository.findByProductionOrderId(productionOrderId);
        if (tasks == null) {
            return null;
        }
        TaskEntity found = null;
        for (TaskEntity task : tasks) {
            if (!TaskEntity.CINCHO_MATERIALS_TASK_NOTE.equals(task.getObservations())
                    || "CANCELLED".equals(task.getStatus())
                    || "COMPLETED".equals(task.getStatus())) {
                continue;
            }
            if (found == null || (task.getId() != null && (found.getId() == null || task.getId() < found.getId()))) {
                found = task;
            }
        }
        return found;
    }

    /** Copia a la línea de la tarea de materiales el producto, color, cantidad y notas de la línea de la orden. */
    private void fillFromLine(TaskItemEntity taskLine, ProductionOrderItemEntity line) {
        ProductEntity product = fillIdentityFromLine(taskLine, line);
        boolean requiresMaterials = product == null || !Boolean.FALSE.equals(product.getRequiresMaterials());
        taskLine.setQuantity(lineQuantity(line));
        taskLine.setObservations(line.getObservations());
        taskLine.setMaterialsDelivered(!requiresMaterials);
        taskLine.setMaterialsDeliveredAt(!requiresMaterials ? GuatemalaDateTime.now() : null);
    }

    /** Copia producto y color (con su código y nombre) de la línea de la orden; devuelve el producto. */
    private ProductEntity fillIdentityFromLine(TaskItemEntity taskLine, ProductionOrderItemEntity line) {
        ProductEntity product = findProduct(line.getProductId());
        String colorName = null;
        if (line.getColorId() != null) {
            Optional<ColorEntity> color = colorRepository.findById(line.getColorId());
            colorName = color == null ? null : color.map(ColorEntity::getName).orElse(null);
        }
        taskLine.setProductId(line.getProductId());
        taskLine.setProductCode(product != null ? product.getCode() : null);
        taskLine.setProductName(product != null ? product.getName() : null);
        taskLine.setColorId(line.getColorId());
        taskLine.setColorName(colorName);
        return product;
    }

    /** Cantidad de la línea; si no la trae, la suma de sus tallas. */
    private int lineQuantity(ProductionOrderItemEntity line) {
        if (line.getQuantity() != null) {
            return line.getQuantity();
        }
        if (line.getSizesData() == null || line.getSizesData().isBlank()) {
            return 0;
        }
        try {
            JsonNode sizes = objectMapper.readTree(line.getSizesData());
            int total = 0;
            if (sizes != null && sizes.isObject()) {
                for (JsonNode value : sizes) {
                    if (value.isNumber() && value.asInt() > 0) {
                        total += value.asInt();
                    }
                }
            }
            return total;
        } catch (Exception e) {
            return 0;
        }
    }

    private static String lineLabel(
            ProductionOrderItemEntity line,
            Map<Long, ProductEntity> products,
            Map<Long, ColorEntity> colors) {
        ProductEntity product = line.getProductId() == null ? null : products.get(line.getProductId());
        String productLabel;
        if (product != null && product.getCode() != null && !product.getCode().isBlank()) {
            productLabel = product.getCode();
        } else if (line.getProductId() != null) {
            productLabel = "producto #" + line.getProductId();
        } else {
            productLabel = "línea #" + line.getId();
        }
        if (line.getColorId() == null) {
            return productLabel;
        }
        ColorEntity color = colors.get(line.getColorId());
        String colorLabel = color != null && color.getName() != null && !color.getName().isBlank()
                ? color.getName()
                : "color #" + line.getColorId();
        return productLabel + " / " + colorLabel;
    }

    private Map<Long, ProductEntity> loadProducts(List<ProductionOrderItemEntity> lines) {
        Set<Long> ids = lines.stream()
                .map(ProductionOrderItemEntity::getProductId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<ProductEntity> found = productRepository.findAllById(ids);
        if (found == null) {
            return Map.of();
        }
        Map<Long, ProductEntity> byId = new HashMap<>();
        for (ProductEntity product : found) {
            if (product.getId() != null) {
                byId.putIfAbsent(product.getId(), product);
            }
        }
        return byId;
    }

    private Map<Long, ColorEntity> loadColors(List<ProductionOrderItemEntity> lines) {
        Set<Long> ids = lines.stream()
                .map(ProductionOrderItemEntity::getColorId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<ColorEntity> found = colorRepository.findAllById(ids);
        if (found == null) {
            return Map.of();
        }
        Map<Long, ColorEntity> byId = new HashMap<>();
        for (ColorEntity color : found) {
            if (color.getId() != null) {
                byId.putIfAbsent(color.getId(), color);
            }
        }
        return byId;
    }

    private static Set<Long> idsOf(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return new HashSet<>();
        }
        Set<Long> out = new HashSet<>();
        for (Long id : ids) {
            if (id != null) {
                out.add(id);
            }
        }
        return out;
    }

    /**
     * Misma clave con la que la línea queda guardada: producto, color y marca.
     * En MARCAS la marca se normaliza a mayúsculas; en los demás tipos no se guarda.
     */
    private static boolean samePersistedKey(
            String orderType, ProductionOrderItemEntity line, ProductionOrderItemRequest request) {
        return Objects.equals(line.getProductId(), request.getProductId())
                && Objects.equals(line.getColorId(), request.getColorId())
                && Objects.equals(storedBrand(orderType, line.getBrandName()), storedBrand(orderType, request.getBrandName()));
    }

    /** Igual que {@code ProductionOrderController}: la marca solo se persiste en órdenes MARCAS. */
    private static String storedBrand(String orderType, String brandName) {
        if (!"MARCAS".equals(orderType)) {
            return null;
        }
        String normalized = String.valueOf(brandName == null ? "" : brandName).trim().toUpperCase();
        return normalized.isEmpty() ? null : normalized;
    }

    private ProductionOrderItemEntity newLine(
            Long productionOrderId, String orderType, ProductionOrderItemRequest request) {
        return ProductionOrderItemEntity.builder()
                .productionOrderId(productionOrderId)
                .productId(request.getProductId())
                .colorId(request.getColorId())
                .brandName(storedBrand(orderType, request.getBrandName()))
                .quantity(request.getQuantity())
                .warehouseReceivedQty(0)
                .sizesData(sizesJson(request))
                .observations(request.getObservations())
                .unitPrice(request.getUnitPrice())
                .unitPricesJson(unitPricesJson(request.getUnitPrices()))
                .build();
    }

    private void apply(ProductionOrderItemEntity line, String orderType, ProductionOrderItemRequest request) {
        line.setProductId(request.getProductId());
        line.setColorId(request.getColorId());
        line.setBrandName(storedBrand(orderType, request.getBrandName()));
        line.setQuantity(request.getQuantity());
        line.setSizesData(sizesJson(request));
        line.setObservations(request.getObservations());
        line.setUnitPrice(request.getUnitPrice());
        line.setUnitPricesJson(unitPricesJson(request.getUnitPrices()));
    }

    private String sizesJson(ProductionOrderItemRequest request) {
        if (request == null || request.getSizes() == null) {
            return null;
        }
        if (CinchoProductUtils.tracksSizeBreakdown(findProduct(request.getProductId()))) {
            return CinchoSizeKeys.toJson(CinchoSizeKeys.aggregate(request.getSizes()));
        }
        return writeJson(request.getSizes());
    }

    private ProductEntity findProduct(Long productId) {
        if (productId == null) {
            return null;
        }
        Optional<ProductEntity> found = productRepository.findById(productId);
        if (found == null || found.isEmpty()) {
            return null;
        }
        return found.get();
    }

    private String unitPricesJson(Map<String, BigDecimal> unitPrices) {
        if (unitPrices == null || unitPrices.isEmpty()) {
            return null;
        }
        return writeJson(unitPrices);
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return null;
        }
    }
}
