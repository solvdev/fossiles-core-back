package com.fossiles.fossilescorebackend.application.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.dto.request.ProductShipmentRequest;
import com.fossiles.fossilescorebackend.application.dto.response.PartialReleaseLineResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ColorEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductShipmentDetailEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderPartialReleaseLineEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ColorRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderPartialReleaseLineRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Reglas para editar los productos de un envío de una OPV/OPC de Luis Felipe que todavía no sale.
 *
 * <p>Esas piezas ya están vendidas y viven en la reserva: el envío no descarga Bodega PT ni Devoluciones, y lo que
 * se cobra sale de los precios de la orden. Por eso un envío así solo puede llevar productos de su orden y, de cada
 * uno, a lo más lo que la orden todavía tiene sin enviar. Con otra cosa saldría mercadería sin salida de inventario
 * y sin precio. Lo que no es de la orden va por «Envío directo LF» o se agrega primero a la orden.
 */
@Service
@RequiredArgsConstructor
public class LfOrderShipmentEditService {

    private final ProductionOrderPartialReleaseService partialReleaseService;
    private final ProductionOrderItemRepository productionOrderItemRepository;
    private final ProductionOrderPartialReleaseLineRepository releaseLineRepository;
    private final ProductRepository productRepository;
    private final ColorRepository colorRepository;
    private final ObjectMapper objectMapper;

    /** ¿Cambian las cantidades (producto, color y talla) respecto a lo que el envío ya tiene? */
    public boolean quantitiesChanged(
            List<ProductShipmentDetailEntity> current,
            List<ProductShipmentRequest.ProductShipmentDetailRequest> wanted) {
        return !currentBySize(current).equals(wantedBySize(wanted));
    }

    /**
     * Cada línea que sube de cantidad (o es nueva) tiene que ser de la orden y caber en su pendiente: pedido menos lo
     * que llevan los demás envíos vigentes, los otros parciales confirmados y las cajas armadas en bodega. Lo que el
     * envío ya traía y no sube no se vuelve a juzgar.
     */
    public void assertLinesFitOrder(
            ProductionOrderEntity order,
            Long ownReleaseId,
            List<ProductShipmentDetailEntity> current,
            List<ProductShipmentRequest.ProductShipmentDetailRequest> wanted) throws BusinessException {
        Map<String, Integer> currentBySize = currentBySize(current);
        Map<String, Integer> currentByProductColor = new HashMap<>();
        for (ProductShipmentDetailEntity d : current) {
            currentByProductColor.merge(productColorKey(d.getProductId(), d.getColorId()), units(d.getQuantity()),
                    Integer::sum);
        }
        Map<String, Integer> wantedBySize = wantedBySize(wanted);
        Map<String, Integer> wantedByProductColor = new HashMap<>();
        Map<String, ProductShipmentRequest.ProductShipmentDetailRequest> sample = new HashMap<>();
        for (ProductShipmentRequest.ProductShipmentDetailRequest line : wanted) {
            wantedByProductColor.merge(productColorKey(line.getProductId(), line.getColorId()),
                    units(line.getQuantity()), Integer::sum);
            sample.putIfAbsent(sizeKey(line.getProductId(), line.getColorId(), line.getSize()), line);
            sample.putIfAbsent(productColorKey(line.getProductId(), line.getColorId()), line);
        }

        // Pendiente de la orden; ya descuenta lo que este envío trae ahora. La liberación de la que nace el envío
        // no se resta: mientras está confirmada sus piezas todavía no están en el envío y lo dejarían sin cupo.
        Map<String, Integer> pendingBySize = new HashMap<>();
        Map<String, Integer> pendingByProductColor = new HashMap<>();
        Set<String> sizedProductColors = new HashSet<>();
        Set<String> unsizedProductColors = new HashSet<>();
        for (PartialReleaseLineResponse row : partialReleaseService.availabilityRowsForOrder(order.getId(), ownReleaseId)) {
            String pc = productColorKey(row.getProductId(), row.getColorId());
            if (row.getOrderedSizes() != null && !row.getOrderedSizes().isEmpty()) {
                sizedProductColors.add(pc);
                row.getOrderedSizes().keySet().forEach(size ->
                        pendingBySize.putIfAbsent(sizeKey(row.getProductId(), row.getColorId(), size), 0));
                if (row.getPendingSizes() != null) {
                    row.getPendingSizes().forEach((size, qty) -> pendingBySize.merge(
                            sizeKey(row.getProductId(), row.getColorId(), size), qty == null ? 0 : qty, Integer::sum));
                }
            } else {
                unsizedProductColors.add(pc);
                pendingByProductColor.merge(pc, row.getPendingTotal() == null ? 0 : row.getPendingTotal(),
                        Integer::sum);
            }
        }

        Set<String> checkedProductColors = new HashSet<>();
        for (Map.Entry<String, Integer> e : wantedBySize.entrySet()) {
            ProductShipmentRequest.ProductShipmentDetailRequest line = sample.get(e.getKey());
            String pc = productColorKey(line.getProductId(), line.getColorId());
            int wantedQty = e.getValue();
            if (pendingBySize.containsKey(e.getKey())) {
                int had = currentBySize.getOrDefault(e.getKey(), 0);
                if (wantedQty > had) {
                    int max = had + pendingBySize.get(e.getKey());
                    if (wantedQty > max) {
                        throw tooMany(order, line, true, wantedQty, max);
                    }
                }
                continue;
            }
            if (unsizedProductColors.contains(pc)) {
                // Producto sin tallas en la orden: se mide por producto y color, una sola vez.
                if (!checkedProductColors.add(pc)) {
                    continue;
                }
                int had = currentByProductColor.getOrDefault(pc, 0);
                int total = wantedByProductColor.getOrDefault(pc, 0);
                if (total > had) {
                    int max = had + pendingByProductColor.getOrDefault(pc, 0);
                    if (total > max) {
                        throw tooMany(order, line, false, total, max);
                    }
                }
                continue;
            }
            if (wantedQty <= currentBySize.getOrDefault(e.getKey(), 0)) {
                continue; // ya venía en el envío y no sube
            }
            if (sizedProductColors.contains(pc)) {
                throw new BusinessException(describe(line, true) + ": esa talla no está en la orden "
                        + order.getCode() + ". Agréguela a la orden o envíela con «Envío directo LF».");
            }
            throw new BusinessException(describe(line, false) + " no está en la orden " + order.getCode()
                    + ". Este envío solo puede llevar productos de su orden: agréguelo a la orden o envíelo "
                    + "con «Envío directo LF».");
        }
    }

    /**
     * Deja las líneas del parcial iguales a lo que el envío lleva ahora, para que el panel de liberaciones muestre lo
     * mismo que el documento. El pendiente de la orden ya se calcula con las líneas del envío.
     */
    public void syncReleaseLines(
            Long releaseId,
            Long productionOrderId,
            List<ProductShipmentRequest.ProductShipmentDetailRequest> wanted) throws BusinessException {
        if (releaseId == null || productionOrderId == null) {
            return;
        }
        List<ProductionOrderItemEntity> items = productionOrderItemRepository.findByProductionOrderId(productionOrderId);
        Map<Long, Integer> quantityByItem = new LinkedHashMap<>();
        Map<Long, Map<String, Integer>> sizesByItem = new LinkedHashMap<>();
        for (ProductShipmentRequest.ProductShipmentDetailRequest line : wanted) {
            int qty = units(line.getQuantity());
            if (qty <= 0) {
                continue;
            }
            String size = normalizeSize(line.getSize());
            ProductionOrderItemEntity target = null;
            String targetSize = null;
            for (ProductionOrderItemEntity item : items) {
                if (!Objects.equals(item.getProductId(), line.getProductId())
                        || !Objects.equals(item.getColorId(), line.getColorId())) {
                    continue;
                }
                Map<String, BigDecimal> itemSizes = com.fossiles.fossilescorebackend.infrastructure.util
                        .ProductInventorySizesJson.parse(item.getSizesData());
                String match = itemSizes.keySet().stream()
                        .filter(k -> normalizeSize(k).equals(size)).findFirst().orElse(null);
                if (match != null) {
                    target = item;
                    targetSize = match;
                    break;
                }
                if (target == null && itemSizes.isEmpty()) {
                    target = item;
                }
            }
            if (target == null) {
                continue; // línea que no es de la orden (venía de antes): no tiene dónde reflejarse en el parcial
            }
            if (targetSize != null) {
                sizesByItem.computeIfAbsent(target.getId(), k -> new LinkedHashMap<>())
                        .merge(targetSize, qty, Integer::sum);
            } else {
                quantityByItem.merge(target.getId(), qty, Integer::sum);
            }
        }
        Set<Long> itemIds = new HashSet<>(quantityByItem.keySet());
        itemIds.addAll(sizesByItem.keySet());
        if (itemIds.isEmpty()) {
            return;
        }
        Map<Long, ProductionOrderPartialReleaseLineEntity> existing = new HashMap<>();
        for (ProductionOrderPartialReleaseLineEntity row : releaseLineRepository.findByReleaseId(releaseId)) {
            if (existing.putIfAbsent(row.getProductionOrderItemId(), row) != null
                    || !itemIds.contains(row.getProductionOrderItemId())) {
                releaseLineRepository.delete(row);
            }
        }
        for (Long itemId : itemIds) {
            Map<String, Integer> sizes = sizesByItem.get(itemId);
            ProductionOrderPartialReleaseLineEntity row = existing.get(itemId);
            if (row == null) {
                row = ProductionOrderPartialReleaseLineEntity.builder()
                        .releaseId(releaseId).productionOrderItemId(itemId).build();
            }
            if (sizes != null && !sizes.isEmpty()) {
                row.setQuantity(null);
                try {
                    row.setSizesData(objectMapper.writeValueAsString(sizes));
                } catch (JsonProcessingException ex) {
                    throw new BusinessException("No se pudieron guardar las tallas del parcial.");
                }
            } else {
                row.setQuantity(quantityByItem.get(itemId));
                row.setSizesData(null);
            }
            releaseLineRepository.save(row);
        }
    }

    // ---------------------------------------------------------------- helpers

    private BusinessException tooMany(
            ProductionOrderEntity order,
            ProductShipmentRequest.ProductShipmentDetailRequest line,
            boolean withSize,
            int wanted,
            int max) {
        return new BusinessException(describe(line, withSize) + ": el envío pide " + wanted + " y de la orden "
                + order.getCode() + " solo se pueden enviar " + Math.max(0, max)
                + " (pedido menos lo que ya va en otros envíos, parciales y cajas). "
                + "Si hace falta más, suba la cantidad en la orden o use «Envío directo LF».");
    }

    private String describe(ProductShipmentRequest.ProductShipmentDetailRequest line, boolean withSize) {
        ProductEntity product = line.getProductId() == null
                ? null : productRepository.findById(line.getProductId()).orElse(null);
        String text = product != null
                ? (product.getCode() + " " + (product.getName() == null ? "" : product.getName())).trim()
                : "Producto #" + line.getProductId();
        if (line.getColorId() != null) {
            String color = colorRepository.findById(line.getColorId()).map(ColorEntity::getName).orElse(null);
            if (color != null && !color.isBlank()) {
                text += " " + color;
            }
        }
        String size = normalizeSize(line.getSize());
        if (withSize && !size.isEmpty()) {
            text += " talla " + size;
        }
        return text;
    }

    private static Map<String, Integer> currentBySize(List<ProductShipmentDetailEntity> current) {
        Map<String, Integer> out = new HashMap<>();
        for (ProductShipmentDetailEntity d : current) {
            int qty = units(d.getQuantity());
            if (qty > 0) {
                out.merge(sizeKey(d.getProductId(), d.getColorId(), d.getSizeLabel()), qty, Integer::sum);
            }
        }
        return out;
    }

    private static Map<String, Integer> wantedBySize(List<ProductShipmentRequest.ProductShipmentDetailRequest> wanted) {
        Map<String, Integer> out = new HashMap<>();
        for (ProductShipmentRequest.ProductShipmentDetailRequest line : wanted) {
            int qty = units(line.getQuantity());
            if (qty > 0) {
                out.merge(sizeKey(line.getProductId(), line.getColorId(), line.getSize()), qty, Integer::sum);
            }
        }
        return out;
    }

    private static int units(BigDecimal quantity) {
        return quantity == null ? 0 : quantity.setScale(0, RoundingMode.HALF_UP).intValue();
    }

    private static String normalizeSize(String size) {
        return size == null ? "" : size.trim().toUpperCase(Locale.ROOT);
    }

    private static String productColorKey(Long productId, Long colorId) {
        return productId + "|" + (colorId == null ? "" : colorId);
    }

    private static String sizeKey(Long productId, Long colorId, String size) {
        return productColorKey(productId, colorId) + "|" + normalizeSize(size);
    }
}
