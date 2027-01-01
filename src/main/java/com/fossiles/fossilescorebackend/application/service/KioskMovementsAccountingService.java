package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.response.KioscoMovementResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskMovementsAccountingResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskMovementsAccountingStockResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ColorEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.KioscoMovementEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.KioscoMovementType;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.KioscoStockEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LocationEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ColorRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioscoMovementRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioscoStockRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioskSaleRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.LocationRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductShipmentRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.TaxInvoiceRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.ProductInventorySizesJson;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class KioskMovementsAccountingService {

    private final KioscoInventoryService kioscoInventoryService;
    private final KioscoMovementRepository kioscoMovementRepository;
    private final KioscoStockRepository kioscoStockRepository;
    private final KioskSaleRepository kioskSaleRepository;
    private final TaxInvoiceRepository taxInvoiceRepository;
    private final ProductShipmentRepository productShipmentRepository;
    private final ProductRepository productRepository;
    private final ColorRepository colorRepository;
    private final LocationRepository locationRepository;

    @Transactional(readOnly = true)
    public List<KioskMovementsAccountingStockResponse> listStocks(
            Long locationId,
            Long productId,
            Long colorId,
            String productTerm
    ) throws BusinessException {
        if (locationId == null) {
            throw new BusinessException("Selecciona un kiosko para consultar el inventario.");
        }

        List<KioscoStockEntity> stocks = kioscoStockRepository
                .findByLocationIdOrderByProductIdAscColorIdAscHardwareConditionAsc(locationId);
        String term = normalizeTerm(productTerm);

        List<KioskMovementsAccountingStockResponse> out = new ArrayList<>();
        for (KioscoStockEntity stock : stocks) {
            if (productId != null && !Objects.equals(stock.getProductId(), productId)) {
                continue;
            }
            if (colorId != null && !Objects.equals(stock.getColorId(), colorId)) {
                continue;
            }
            ProductEntity product = resolveProduct(stock);
            ColorEntity color = resolveColor(stock);
            LocationEntity location = resolveLocation(stock);
            if (term != null) {
                String haystack = (
                        (product != null ? nullToEmpty(product.getCode()) : "")
                        + " "
                        + (product != null ? nullToEmpty(product.getName()) : "")
                ).toLowerCase(Locale.ROOT);
                if (!haystack.contains(term)) {
                    continue;
                }
            }
            out.add(toStockResponse(stock, product, color, location));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public List<KioskMovementsAccountingResponse> listMovements(
            Long locationId,
            Long stockId,
            Long productId,
            Long colorId,
            String productTerm,
            KioscoMovementType type,
            LocalDate from,
            LocalDate to,
            String referenceTerm,
            String reasonContains,
            String sizeKey,
            Boolean affectsStockOnly
    ) throws BusinessException {
        if (stockId == null && locationId == null) {
            throw new BusinessException("Indica un kiosko o selecciona un producto/color del listado.");
        }

        List<KioscoMovementEntity> raw;
        if (stockId != null) {
            raw = kioscoMovementRepository.findByKioscoStockIdOrderByCreatedAtDescIdDesc(stockId);
        } else if (locationId != null && (productId != null || colorId != null)) {
            raw = kioscoMovementRepository.findByLocationAndFilters(locationId, productId, colorId);
        } else {
            raw = kioscoMovementRepository.findByLocationIdOrderByCreatedAtDesc(locationId);
        }

        LocalDateTime fromDt = from != null ? from.atStartOfDay() : null;
        LocalDateTime toDtExclusive = to != null ? to.plusDays(1).atStartOfDay() : null;
        String reasonTerm = normalizeTerm(reasonContains);
        String refTerm = normalizeTerm(referenceTerm);
        String prodTerm = normalizeTerm(productTerm);
        String sizeNorm = sizeKey != null ? ProductInventorySizesJson.normalizeKey(sizeKey) : null;

        List<KioskMovementsAccountingResponse> out = new ArrayList<>();
        for (KioscoMovementEntity m : raw) {
            KioscoStockEntity stock = m.getKioscoStock();
            if (stock == null && m.getKioscoStockId() != null) {
                stock = kioscoStockRepository.findById(m.getKioscoStockId()).orElse(null);
            }
            if (productId != null && (stock == null || !Objects.equals(stock.getProductId(), productId))) {
                continue;
            }
            if (colorId != null && (stock == null || !Objects.equals(stock.getColorId(), colorId))) {
                continue;
            }
            if (type != null && m.getMovementType() != type) {
                continue;
            }
            if (Boolean.TRUE.equals(affectsStockOnly) && !Boolean.TRUE.equals(m.getAffectsStock())) {
                continue;
            }
            if (sizeNorm != null && !sizeNorm.isEmpty()) {
                String mk = ProductInventorySizesJson.normalizeKey(m.getSizeKey());
                if (!sizeNorm.equals(mk)) {
                    continue;
                }
            }
            if (fromDt != null && (m.getCreatedAt() == null || m.getCreatedAt().isBefore(fromDt))) {
                continue;
            }
            if (toDtExclusive != null && (m.getCreatedAt() == null || !m.getCreatedAt().isBefore(toDtExclusive))) {
                continue;
            }
            if (reasonTerm != null) {
                String reason = nullToEmpty(m.getReason()).toLowerCase(Locale.ROOT);
                if (!reason.contains(reasonTerm)) {
                    continue;
                }
            }

            KioskMovementsAccountingResponse dto = toAccountingResponse(m);

            if (prodTerm != null) {
                String haystack = (
                        nullToEmpty(dto.getCodigoProducto())
                        + " " + nullToEmpty(dto.getProducto())
                ).toLowerCase(Locale.ROOT);
                if (!haystack.contains(prodTerm)) {
                    continue;
                }
            }

            if (refTerm != null) {
                String haystack = (
                        nullToEmpty(dto.getReferencia())
                        + " " + nullToEmpty(dto.getResumenReferencia())
                        + " " + nullToEmpty(dto.getNumeroInternoFactura())
                        + " " + nullToEmpty(dto.getNumeroVenta())
                        + " " + nullToEmpty(dto.getBoletaFisica())
                ).toLowerCase(Locale.ROOT);
                if (!haystack.contains(refTerm)) {
                    continue;
                }
            }
            out.add(dto);
        }

        applySizeLevelStock(out, raw);
        return out;
    }

    /**
     * Rellena stockAntesTalla/stockDespuesTalla rejugando el historial por size_key.
     * stockAntes/stockDespues siguen siendo el saldo del color.
     */
    private void applySizeLevelStock(
            List<KioskMovementsAccountingResponse> out,
            List<KioscoMovementEntity> raw
    ) {
        if (out.isEmpty() || raw.isEmpty()) {
            return;
        }

        Map<Long, List<KioscoMovementEntity>> byStock = raw.stream()
                .filter(m -> m.getKioscoStockId() != null)
                .collect(Collectors.groupingBy(KioscoMovementEntity::getKioscoStockId));

        Map<Long, int[]> sizeBalanceByMovementId = new HashMap<>();
        for (List<KioscoMovementEntity> stockMoves : byStock.values()) {
            stockMoves.sort(Comparator
                    .comparing(KioscoMovementEntity::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(KioscoMovementEntity::getId, Comparator.nullsLast(Comparator.naturalOrder())));

            Map<String, Integer> runningBySize = new HashMap<>();
            for (KioscoMovementEntity m : stockMoves) {
                if (!Boolean.TRUE.equals(m.getAffectsStock())) {
                    continue;
                }
                String size = ProductInventorySizesJson.normalizeKey(m.getSizeKey());
                if (size.isEmpty()) {
                    continue;
                }
                int before = runningBySize.getOrDefault(size, 0);
                int after = Math.max(0, before + signedDelta(m));
                runningBySize.put(size, after);
                if (m.getId() != null) {
                    sizeBalanceByMovementId.put(m.getId(), new int[]{before, after});
                }
            }
        }

        for (KioskMovementsAccountingResponse dto : out) {
            if (dto.getId() == null || dto.getTalla() == null || dto.getTalla().isBlank()) {
                continue;
            }
            int[] bal = sizeBalanceByMovementId.get(dto.getId());
            if (bal != null) {
                dto.setStockAntesTalla(bal[0]);
                dto.setStockDespuesTalla(bal[1]);
            }
        }
    }

    private static int signedDelta(KioscoMovementEntity movement) {
        if (movement == null || movement.getMovementType() == null) {
            return safeInt(movement != null ? movement.getStockAfter() : null)
                    - safeInt(movement != null ? movement.getStockBefore() : null);
        }
        int qty = safeInt(movement.getQuantity());
        return switch (movement.getMovementType()) {
            case ENTRADA, TRASLADO_ENTRADA, DEVOLUCION_CLIENTE, ANULACION -> qty;
            case VENTA, DEVOLUCION_DEPOSITO, DEVOLUCION_A_CLIENTE, TRASLADO_SALIDA, MERMA, SALIDA -> -qty;
            case AJUSTE, CAMBIO -> safeInt(movement.getStockAfter()) - safeInt(movement.getStockBefore());
        };
    }

    private static int safeInt(Integer value) {
        return value != null ? value : 0;
    }

    private KioskMovementsAccountingStockResponse toStockResponse(
            KioscoStockEntity stock,
            ProductEntity product,
            ColorEntity color,
            LocationEntity location
    ) {
        Map<String, Integer> tallas = new LinkedHashMap<>();
        for (Map.Entry<String, BigDecimal> e : ProductInventorySizesJson.parse(stock.getSizesData()).entrySet()) {
            tallas.put(e.getKey(), e.getValue() != null ? e.getValue().intValue() : 0);
        }
        return KioskMovementsAccountingStockResponse.builder()
                .id(stock.getId())
                .locationId(stock.getLocationId())
                .kiosko(location != null ? location.getName() : null)
                .codigoKiosko(location != null ? location.getCode() : null)
                .productId(stock.getProductId())
                .codigoProducto(product != null ? product.getCode() : null)
                .producto(product != null ? product.getName() : null)
                .colorId(stock.getColorId())
                .color(color != null ? color.getName() : null)
                .cantidad(safeInt(stock.getCurrentStock()))
                .minimo(safeInt(stock.getMinimumStock()))
                .herraje(stock.getHardwareCondition())
                .tallas(tallas.isEmpty() ? null : tallas)
                .build();
    }

    private KioskMovementsAccountingResponse toAccountingResponse(KioscoMovementEntity entity) {
        KioscoMovementResponse base = kioscoInventoryService.toMovementResponse(entity);

        KioskMovementsAccountingResponse.KioskMovementsAccountingResponseBuilder builder =
                KioskMovementsAccountingResponse.builder()
                        .id(base.getId())
                        .kioscoStockId(base.getKioscoStockId())
                        .fecha(base.getCreatedAt())
                        .kiosko(base.getLocationName())
                        .codigoProducto(base.getProductCode())
                        .producto(base.getProductName())
                        .color(base.getColorName())
                        .talla(base.getSizeKey())
                        .tipoMovimiento(base.getMovementType())
                        .cantidad(base.getQuantity())
                        .stockAntes(base.getStockBefore())
                        .stockDespues(base.getStockAfter())
                        .referencia(base.getReferenceNumber())
                        .tipoReferencia(base.getReferenceType())
                        .boletaFisica(base.getPhysicalSlipNumber())
                        .motivo(base.getReason())
                        .usuario(base.getUsername());

        enrichFromSaleAndInvoice(entity, base, builder);
        return builder.build();
    }

    private void enrichFromSaleAndInvoice(
            KioscoMovementEntity entity,
            KioscoMovementResponse base,
            KioskMovementsAccountingResponse.KioskMovementsAccountingResponseBuilder builder
    ) {
        if (entity.getReferenceId() == null) {
            String refSummary = base.getReferenceNumber();
            if (base.getPhysicalSlipNumber() != null && !base.getPhysicalSlipNumber().isBlank()) {
                refSummary = (refSummary != null ? refSummary + " · " : "")
                        + "Boleta " + base.getPhysicalSlipNumber();
            }
            builder.resumenReferencia(refSummary);
            return;
        }

        boolean isSaleMovement = "INVOICE".equals(base.getReferenceType())
                || KioscoInventoryService.REFERENCE_TYPE_POS_SALE.equals(base.getReferenceType())
                || entity.getMovementType() == KioscoMovementType.VENTA
                || entity.getMovementType() == KioscoMovementType.ANULACION;

        if (isSaleMovement) {
            kioskSaleRepository.findById(entity.getReferenceId()).ifPresent(sale -> {
                builder.numeroVenta(sale.getSaleNumber())
                        .totalVenta(sale.getTotalAmount())
                        .formaPago(sale.getPaymentMethod())
                        .cardAuthNumber(sale.getCardAuthNumber())
                        .cardLast4(sale.getCardLast4())
                        .cardBrand(sale.getCardBrand())
                        .cardAmount(sale.getCardAmount())
                        .cardVoucherAmount(sale.getCardVoucherAmount())
                        .cardVoucherDifference(diffMoney(
                                sale.getCardVoucherAmount(), KioskPosService.firstCardInvoiceAmount(sale)))
                        .card2AuthNumber(sale.getCard2AuthNumber())
                        .card2Last4(sale.getCard2Last4())
                        .card2Brand(sale.getCard2Brand())
                        .card2Amount(sale.getCard2Amount())
                        .card2VoucherAmount(sale.getCard2VoucherAmount())
                        .card2VoucherDifference(diffMoney(sale.getCard2VoucherAmount(), sale.getCard2Amount()))
                        .card3AuthNumber(sale.getCard3AuthNumber())
                        .card3Last4(sale.getCard3Last4())
                        .card3Brand(sale.getCard3Brand())
                        .card3Amount(sale.getCard3Amount())
                        .card3VoucherAmount(sale.getCard3VoucherAmount())
                        .card3VoucherDifference(diffMoney(sale.getCard3VoucherAmount(), sale.getCard3Amount()))
                        .card4AuthNumber(sale.getCard4AuthNumber())
                        .card4Last4(sale.getCard4Last4())
                        .card4Brand(sale.getCard4Brand())
                        .card4Amount(sale.getCard4Amount())
                        .card4VoucherAmount(sale.getCard4VoucherAmount())
                        .card4VoucherDifference(diffMoney(sale.getCard4VoucherAmount(), sale.getCard4Amount()));

                StringBuilder summary = new StringBuilder();
                summary.append(sale.getSaleNumber() != null ? sale.getSaleNumber() : "Venta #" + sale.getId());
                if (sale.getTotalAmount() != null) {
                    summary.append(" · Q").append(sale.getTotalAmount().toPlainString());
                }
                builder.resumenReferencia(summary.toString());

                if (sale.getInvoiceId() != null) {
                    taxInvoiceRepository.findById(sale.getInvoiceId()).ifPresent(invoice ->
                            builder.numeroInternoFactura(invoice.getInternalNumber())
                    );
                }
            });
            return;
        }

        if ("SHIPMENT".equals(base.getReferenceType())) {
            productShipmentRepository.findById(entity.getReferenceId())
                    .ifPresent(s -> builder.resumenReferencia("Envío " + s.getShipmentNumber()));
            return;
        }

        builder.resumenReferencia(base.getReferenceNumber() != null
                ? base.getReferenceNumber()
                : "Ref #" + entity.getReferenceId());
    }

    private ProductEntity resolveProduct(KioscoStockEntity stock) {
        if (stock.getProduct() != null) {
            return stock.getProduct();
        }
        return stock.getProductId() != null
                ? productRepository.findById(stock.getProductId()).orElse(null)
                : null;
    }

    private ColorEntity resolveColor(KioscoStockEntity stock) {
        if (stock.getColor() != null) {
            return stock.getColor();
        }
        return stock.getColorId() != null
                ? colorRepository.findById(stock.getColorId()).orElse(null)
                : null;
    }

    private LocationEntity resolveLocation(KioscoStockEntity stock) {
        if (stock.getLocation() != null) {
            return stock.getLocation();
        }
        return stock.getLocationId() != null
                ? locationRepository.findById(stock.getLocationId()).orElse(null)
                : null;
    }

    private static String normalizeTerm(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String nullToEmpty(String value) {
        return value != null ? value : "";
    }

    private static BigDecimal diffMoney(BigDecimal voucher, BigDecimal expected) {
        if (voucher == null || expected == null) {
            return null;
        }
        return voucher.subtract(expected).setScale(2, RoundingMode.HALF_UP);
    }
}
