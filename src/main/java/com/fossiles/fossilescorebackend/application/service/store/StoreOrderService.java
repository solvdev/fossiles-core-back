package com.fossiles.fossilescorebackend.application.service.store;

import com.fossiles.fossilescorebackend.application.dto.request.OnlineSaleRequest;
import com.fossiles.fossilescorebackend.application.dto.response.OnlineSaleResponse;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderItem;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderRequest;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderResponse;
import com.fossiles.fossilescorebackend.application.service.OnlineSaleService;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ColorEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductWebEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.StoreOrderEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ColorRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.OnlineSaleRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductWebRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.StoreOrderRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Convierte un pedido pagado de la tienda en línea en una venta en línea del ERP. */
@Service
public class StoreOrderService {

    static final String PAYMENT_METHOD = "TARJETA_PAGADO";
    /** Pedido web que se cobra al entregarlo (la misma forma de pago que las ventas por WhatsApp). */
    static final String CASH_ON_DELIVERY = "CONTRA_ENTREGA";
    /** Canal «Página web» de las ventas en línea (el mismo valor que usan la importación y el libro). */
    static final String SOCIAL_NETWORK = "WEB";
    static final String NO_TAX_ID = "CF";
    private static final int MAX_ADDRESS = 500;
    private static final int MAX_OBSERVATIONS = 2000;

    private final StoreOrderRepository storeOrderRepository;
    private final OnlineSaleRepository onlineSaleRepository;
    private final OnlineSaleService onlineSaleService;
    private final ProductRepository productRepository;
    private final ProductWebRepository productWebRepository;
    private final ColorRepository colorRepository;
    /** Usuario al que se atribuyen las ventas de la tienda; null = sin usuario (created_by vacío). */
    private final Long systemUserId;

    public StoreOrderService(StoreOrderRepository storeOrderRepository,
                             OnlineSaleRepository onlineSaleRepository,
                             OnlineSaleService onlineSaleService,
                             ProductRepository productRepository,
                             ProductWebRepository productWebRepository,
                             ColorRepository colorRepository,
                             @Value("${app.store.system-user-id:}") String systemUserId) {
        this.storeOrderRepository = storeOrderRepository;
        this.onlineSaleRepository = onlineSaleRepository;
        this.onlineSaleService = onlineSaleService;
        this.productRepository = productRepository;
        this.productWebRepository = productWebRepository;
        this.colorRepository = colorRepository;
        this.systemUserId = parseUserId(systemUserId);
    }

    /** Venta ya creada para ese pedido, si existe. */
    @Transactional(readOnly = true)
    public Optional<OrderResponse> findExisting(String storeOrderId) {
        return storeOrderRepository.findByStoreOrderId(storeOrderId).map(this::toResponse);
    }

    /**
     * Crea la venta del pedido. Idempotente: el mismo {@code storeOrderId} devuelve siempre la misma venta.
     * Si dos peticiones del mismo pedido llegan a la vez, el índice único de {@code store_order} hace fallar a
     * la segunda y su venta se revierte; el controlador responde entonces con la de la primera.
     */
    @Transactional(rollbackFor = Exception.class)
    public OrderResponse placeOrder(OrderRequest req) {
        String storeOrderId = req.getStoreOrderId().trim();
        Optional<StoreOrderEntity> existing = storeOrderRepository.findByStoreOrderId(storeOrderId);
        if (existing.isPresent()) {
            return toResponse(existing.get());
        }

        List<OnlineSaleRequest.SaleItemRequest> items = resolveItems(req.getItems());

        String nit = trimToNull(req.getNit());
        boolean cashOnDelivery = isCashOnDelivery(req);
        OnlineSaleRequest sale = OnlineSaleRequest.builder()
                .customerName(req.getCustomerName().trim())
                .email(trimToNull(req.getEmail()))
                .phone(req.getPhone().trim())
                .address(deliveryAddress(req))
                .paymentMethod(cashOnDelivery ? CASH_ON_DELIVERY : PAYMENT_METHOD)
                .socialNetwork(SOCIAL_NETWORK)
                .paymentAuthorization(cashOnDelivery ? null : trimToNull(req.getPaymentAuthorization()))
                .invoiceTaxId(nit != null ? nit : NO_TAX_ID)
                .observations(buildObservations(req, storeOrderId))
                .shippingCost(req.getShippingCost())
                .promotionName(discountName(req))
                .promotionDiscount(discountTotal(req))
                .items(items)
                .build();

        OnlineSaleResponse created = onlineSaleService.create(sale, systemUserId);

        storeOrderRepository.saveAndFlush(StoreOrderEntity.builder()
                .storeOrderId(storeOrderId)
                .onlineSaleId(created.getId())
                .build());

        return OrderResponse.builder().saleId(created.getId()).saleNumber(created.getSaleNumber()).build();
    }

    /**
     * Valida las líneas contra el catálogo publicado y arma los ítems de la venta solo con ids: los nombres de
     * producto, código y color los resuelve el servidor, nunca se toman del cliente.
     */
    private List<OnlineSaleRequest.SaleItemRequest> resolveItems(List<OrderItem> orderItems) {
        Set<Long> productIds = orderItems.stream().map(OrderItem::getProductId).collect(Collectors.toSet());
        Set<Long> colorIds = orderItems.stream().map(OrderItem::getColorId).filter(Objects::nonNull)
                .collect(Collectors.toSet());

        Map<Long, ProductEntity> products = new HashMap<>();
        for (ProductEntity product : productRepository.findAllById(productIds)) {
            products.put(product.getId(), product);
        }
        // El pedido ya está pagado (o confirmado contra entrega): basta con que el producto tenga ficha web, aunque lo hayan quitado de la tienda mientras
        // el cliente pagaba. Rechazarlo dejaría un cobro sin venta.
        Set<Long> inStore = productWebRepository.findByProductIdIn(productIds).stream()
                .map(ProductWebEntity::getProductId)
                .collect(Collectors.toSet());
        Set<Long> knownColors = colorIds.isEmpty()
                ? Set.of()
                : colorRepository.findAllById(colorIds).stream().map(ColorEntity::getId).collect(Collectors.toSet());

        List<OnlineSaleRequest.SaleItemRequest> items = new ArrayList<>();
        for (OrderItem line : orderItems) {
            ProductEntity product = products.get(line.getProductId());
            if (product == null || !inStore.contains(line.getProductId())
                    || (line.getUnitPrice() == null && !StoreCatalogService.isSellable(product))) {
                throw unprocessable("El producto " + line.getProductId() + " no está disponible en la tienda.");
            }
            if (line.getColorId() != null && !knownColors.contains(line.getColorId())) {
                throw unprocessable("El color " + line.getColorId() + " no existe.");
            }
            items.add(OnlineSaleRequest.SaleItemRequest.builder()
                    .productId(product.getId())
                    .colorId(line.getColorId())
                    // Solo los cinchos se venden por talla; «UNICA» no se guarda en la venta.
                    .size(StoreCatalogService.usesSizes(product) ? trimToNull(line.getSize()) : null)
                    .quantity(line.getQuantity())
                    .unitPrice(line.getUnitPrice() != null
                            ? line.getUnitPrice()
                            : StoreCatalogService.currentPrice(product))
                    .build());
        }
        return items;
    }

    /**
     * Dirección de entrega con las indicaciones que escribió el cliente («avisar en garita», «tocar la puerta»). Van aquí
     * y no en observaciones porque son para quien entrega: las observaciones las lee producción.
     */
    static String deliveryAddress(OrderRequest req) {
        String notes = trimToNull(req.getNotes());
        String hint = notes == null ? "" : " (Indicaciones: " + notes.replaceAll("\\s+", " ") + ")";
        hint = truncate(hint, MAX_ADDRESS / 2);
        return truncate(req.getAddress().trim() + ", " + req.getDepartment().trim(), MAX_ADDRESS - hint.length()) + hint;
    }

    private static String buildObservations(OrderRequest req, String storeOrderId) {
        List<String> parts = new ArrayList<>();
        if (isCashOnDelivery(req)) {
            parts.add("Pago contra entrega");
        }
        String promotion = trimToNull(req.getPromotionName());
        if (promotion != null) {
            parts.add("Promoción " + promotion);
        }
        String code = trimToNull(req.getCustomerCode());
        if (code != null) {
            parts.add("Código de cliente " + code);
        }
        if (Boolean.TRUE.equals(req.getGiftWrap())) {
            parts.add("Empaque de regalo");
        }
        String transactionId = trimToNull(req.getTransactionId());
        if (transactionId != null) {
            parts.add("Transacción " + transactionId);
        }
        if (!isCashOnDelivery(req) && trimToNull(req.getCardLast4()) != null) {
            parts.add("Tarjeta terminada en " + req.getCardLast4());
        }
        parts.add("Pedido web " + storeOrderId);
        return truncate(String.join(" | ", parts), MAX_OBSERVATIONS);
    }

    private static boolean codeDiscounts(OrderRequest req) {
        return trimToNull(req.getCustomerCode()) != null && req.getCodeDiscount() != null && req.getCodeDiscount().signum() > 0;
    }

    /** «NAVIDAD + Código FOS-7K3P», lo que haya. */
    static String discountName(OrderRequest req) {
        String promotion = trimToNull(req.getPromotionName());
        if (!codeDiscounts(req)) {
            return promotion;
        }
        String code = "Código " + req.getCustomerCode().trim();
        return promotion == null ? code : truncate(promotion, 120) + " + " + code;
    }

    static java.math.BigDecimal discountTotal(OrderRequest req) {
        java.math.BigDecimal promo = trimToNull(req.getPromotionName()) == null ? null : req.getPromotionDiscount();
        if (!codeDiscounts(req)) {
            return promo;
        }
        return promo == null ? req.getCodeDiscount() : promo.add(req.getCodeDiscount());
    }

    static boolean isCashOnDelivery(OrderRequest req) {
        return CASH_ON_DELIVERY.equals(req.getPaymentMethod());
    }

    private OrderResponse toResponse(StoreOrderEntity order) {
        String saleNumber = onlineSaleRepository.findById(order.getOnlineSaleId())
                .map(OnlineSaleEntity::getSaleNumber)
                .orElse(null);
        return OrderResponse.builder().saleId(order.getOnlineSaleId()).saleNumber(saleNumber).build();
    }

    private static ResponseStatusException unprocessable(String message) {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, message);
    }

    private static Long parseUserId(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("app.store.system-user-id debe ser el id numérico de un usuario.");
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
