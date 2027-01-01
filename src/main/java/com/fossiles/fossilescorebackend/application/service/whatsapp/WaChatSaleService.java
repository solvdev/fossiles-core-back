package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.dto.request.OnlineSaleRequest;
import com.fossiles.fossilescorebackend.application.dto.response.OnlineSaleResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.KioskPosService;
import com.fossiles.fossilescorebackend.application.service.OnlineSaleService;
import com.fossiles.fossilescorebackend.application.service.store.StoreCatalogService;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Venta que un asesor cierra desde Conversaciones. Crea la venta en línea de siempre (PENDIENTE), le aplica la promoción
 * en línea vigente y el código del cliente, y la deja ligada al chat en wa_order (source = ASESOR) con el mensaje que la
 * originó (oferta, campaña o cumpleaños): de ahí salen las estadísticas de Resultados.
 */
@Service
@RequiredArgsConstructor
public class WaChatSaleService {

    static final Set<String> PAYMENT_METHODS = Set.of("CONTRA_ENTREGA", "CONTRA_ENTREGA_DEPOSITO", "TARJETA_PAGADO",
            "VISALINK_PAGADO", "VISALINK_PENDIENTE", "DEPOSITO_LISTO", "DEPOSITO_PENDIENTE");
    private static final Set<String> SOCIAL_NETWORKS = Set.of("WHATSAPP", "WHATSAPP_2", "FACEBOOK", "INSTAGRAM");
    private static final Set<String> CARRIERS = Set.of("FORZA_DELIVERY", "GUATEX", "MOTORISTA");
    private static final int MAX_LINES = 30;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final WaAccessGuard guard;
    private final WaStore store;
    private final WaSettingsService settings;
    private final WaCustomerCodeService codes;
    private final WaOnlineCodeService onlineCodes;
    private final WaBotTools botTools;
    private final KioskPosService kioskPos;
    private final OnlineSaleService onlineSales;
    private final ProductRepository products;

    @Data
    public static class Item {
        private Long productId;
        private Long colorId;
        private String size;
        private Integer quantity;
        /** Precio acordado con el cliente; sin él se usa el precio del producto. */
        private BigDecimal unitPrice;
    }

    @Data
    public static class SaleForm {
        private List<Item> items;
        private String paymentMethod;
        private String paymentAuthorization;
        private String customerCode;
        private String customerName;
        private String phone;
        private String phone2;
        private String address;
        private String nit;
        private String email;
        private Boolean packaging;
        private BigDecimal shippingCost;
        private String socialNetwork;
        /** Transporte del envío: FORZA_DELIVERY, GUATEX o MOTORISTA. */
        private String shippingCarrier;
        private String salesperson;
        private String notes;
    }

    private record Priced(List<ProductEntity> products, List<BigDecimal> regular, List<BigDecimal> unit, BigDecimal regularTotal,
                          BigDecimal net, String promotionName, BigDecimal promotionDiscount, WaOnlineCodeService.Priced code) {
    }

    // ------------------------------------------------------------------ para llenar el formulario

    /** Lo que ya se sabe del cliente: código, NIT, última dirección y qué mensaje de remarketing está contestando. */
    public Map<String, Object> prefill(long contactId) throws BusinessException {
        guard.assertCanView();
        Map<String, Object> contact = contact(contactId);
        String phone = WaOrderService.localPhone(customerPhone(contact));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ready", ready());
        out.put("customerName", contact.get("name"));
        out.put("phone", phone);
        out.put("socialNetwork", defaultNetwork(contact));
        out.put("origin", origin(contactId));
        if (phone == null || phone.length() < 8) {
            return out;
        }
        Map<String, Object> known = codes.customerByPhone(phone);
        out.put("customerCode", known.get("code"));
        out.put("discounts", known.get("discounts"));
        out.put("nit", known.get("taxId"));
        if (known.get("name") != null) {
            out.put("customerName", known.get("name"));
        }
        List<Map<String, Object>> last = jdbc.queryForList("SELECT address, phone2, email, invoice_tax_id, customer_name "
                + "FROM online_sale WHERE RIGHT(REGEXP_REPLACE(COALESCE(phone, ''), '\\D', '', 'g'), 8) = ? "
                + "AND COALESCE(status, '') NOT IN ('ANULADA', 'CANCELADO') ORDER BY id DESC LIMIT 1",
                phone.substring(phone.length() - 8));
        if (!last.isEmpty()) {
            Map<String, Object> s = last.get(0);
            out.put("address", s.get("address"));
            out.put("phone2", s.get("phone2"));
            out.put("email", s.get("email"));
            if (out.get("nit") == null) {
                out.put("nit", s.get("invoice_tax_id"));
            }
            if (out.get("customerName") == null) {
                out.put("customerName", s.get("customer_name"));
            }
        }
        return out;
    }

    /** Colores (primero los que se fabrican en ese producto) y tallas. */
    public Map<String, Object> productOptions(long productId) throws BusinessException {
        guard.assertCanView();
        ProductEntity product = products.findById(productId)
                .orElseThrow(() -> new BusinessException("Ese producto ya no existe."));
        Set<String> made = botTools.colorsOf(productId).stream()
                .map(c -> WaChatbotService.plain(c).trim()).collect(Collectors.toSet());
        List<Map<String, Object>> colors = new ArrayList<>();
        List<Map<String, Object>> others = new ArrayList<>();
        for (Map<String, Object> c : jdbc.queryForList("SELECT id, name FROM colors WHERE name IS NOT NULL ORDER BY name")) {
            boolean common = made.contains(WaChatbotService.plain(String.valueOf(c.get("name"))).trim());
            Map<String, Object> row = new LinkedHashMap<>(c);
            row.put("common", common);
            (common ? colors : others).add(row);
        }
        colors.addAll(others);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("colors", colors);
        out.put("sizes", StoreCatalogService.usesSizes(product) ? StoreCatalogService.sizesOf(product) : List.of());
        out.put("price", product.getSalePrice());
        return out;
    }

    // ------------------------------------------------------------------ cotizar y vender

    public Map<String, Object> quote(long contactId, SaleForm form) throws BusinessException {
        guard.assertCanView();
        return view(price(contact(contactId), form, false), shipping(form));
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> create(long contactId, SaleForm form) throws BusinessException {
        guard.assertCanView();
        if (!ready()) {
            throw new BusinessException("Falta correr el script 10 de WhatsApp (respuestas rápidas y venta desde el chat).");
        }
        Map<String, Object> contact = contact(contactId);
        String name = required(form.getCustomerName(), "Escribe el nombre del cliente.");
        String address = required(form.getAddress(), "Escribe la dirección de entrega.");
        String phone = WaOrderService.localPhone(required(form.getPhone(), "Escribe el celular del cliente."));
        if (phone == null || phone.length() < 8) {
            throw new BusinessException("El celular debe tener 8 dígitos.");
        }
        if (form.getPaymentMethod() == null || !PAYMENT_METHODS.contains(form.getPaymentMethod())) {
            throw new BusinessException("Elige la forma de pago.");
        }
        Priced priced = price(contact, form, true);
        WaOnlineCodeService.Priced code = priced.code();
        if (code != null && WaOnlineCodeService.INVALID.equals(code.status())) {
            throw new BusinessException(code.message() + " Corrígelo o quítalo para guardar la venta.");
        }
        List<OnlineSaleRequest.SaleItemRequest> items = new ArrayList<>();
        for (int i = 0; i < form.getItems().size(); i++) {
            Item it = form.getItems().get(i);
            items.add(OnlineSaleRequest.SaleItemRequest.builder()
                    .productId(it.getProductId())
                    .colorId(it.getColorId())
                    .size(blankToNull(it.getSize()))
                    .quantity(quantity(it))
                    .unitPrice(priced.unit().get(i))
                    .build());
        }
        BigDecimal codeDiscount = code == null ? BigDecimal.ZERO : code.discount();
        BigDecimal allDiscounts = priced.promotionDiscount().add(codeDiscount);
        Map<String, Object> origin = origin(contactId);
        OnlineSaleResponse sale = onlineSales.create(OnlineSaleRequest.builder()
                .customerName(name)
                .address(address)
                .phone(phone)
                .phone2(WaOrderService.localPhone(form.getPhone2()))
                .email(blankToNull(form.getEmail()))
                .packaging(Boolean.TRUE.equals(form.getPackaging()))
                .paymentMethod(form.getPaymentMethod())
                .paymentAuthorization(blankToNull(form.getPaymentAuthorization()))
                .invoiceTaxId(blankToNull(form.getNit()) == null ? "CF" : form.getNit().trim())
                .shippingCarrier(form.getShippingCarrier() != null && CARRIERS.contains(form.getShippingCarrier())
                        ? form.getShippingCarrier() : "FORZA_DELIVERY")
                .socialNetwork(form.getSocialNetwork() != null && SOCIAL_NETWORKS.contains(form.getSocialNetwork())
                        ? form.getSocialNetwork() : defaultNetwork(contact))
                .salesperson(blankToNull(form.getSalesperson()))
                .saleDate(LocalDate.now(WaOrderService.GT))
                .shippingCost(shipping(form))
                .promotionName(discountName(priced))
                .promotionDiscount(allDiscounts.signum() > 0 ? allDiscounts : null)
                .observations(observations(form, code))
                .items(items)
                .build());

        Long userId = guard.currentUserId();
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        if (code != null) {
            // Con la promoción mejor que el código, codeDiscount va en 0: se registra sin gastar el descuento.
            codes.registerOnline(code.quote(), sale.getId(), sale.getSaleNumber(), sale.getTotalAmount(), codeDiscount, userId);
        }
        jdbc.update("INSERT INTO wa_order (contact_id, phone, status, payment_method, customer_name, data, total, test_mode, "
                        + "online_sale_id, reference, created_at, resolved_at, resolved_by, source, created_by, origin_purpose, "
                        + "origin_message_id, customer_code, discount) "
                        + "VALUES (?, ?, 'VENTA_CREADA', ?, ?, ?, ?, FALSE, ?, ?, ?, ?, ?, 'ASESOR', ?, ?, ?, ?, ?)",
                contactId, contact.get("phone"), cut(form.getPaymentMethod(), 20), cut(name, 160), json(form),
                sale.getTotalAmount(), sale.getId(), cut(blankToNull(form.getPaymentAuthorization()), 80), now, now, userId,
                userId, origin == null ? null : origin.get("purpose"), origin == null ? null : origin.get("id"),
                code == null ? null : code.code(), codeDiscount);
        jdbc.update("UPDATE wa_contact SET name = ? WHERE id = ? AND COALESCE(TRIM(name), '') = ''", cut(name, 120), contactId);
        store.insertNote(contactId, (String) contact.get("phone"),
                contact.get("last_channel") == null ? WaStore.CH_VENTA_LINEA : contact.get("last_channel").toString(),
                WaStore.P_MANUAL, note(sale, code, codeDiscount, origin));

        Map<String, Object> out = view(priced, sale.getShippingCost() == null ? BigDecimal.ZERO : sale.getShippingCost());
        out.put("saleId", sale.getId());
        out.put("saleNumber", sale.getSaleNumber());
        out.put("total", sale.getTotalAmount());
        return out;
    }

    /** Precio de cada línea: normal → promoción en línea vigente (la que más convenga) → código del cliente. */
    private Priced price(Map<String, Object> contact, SaleForm form, boolean saving) throws BusinessException {
        if (form.getItems() == null || form.getItems().isEmpty()) {
            throw new BusinessException("Agrega al menos un producto.");
        }
        if (form.getItems().size() > MAX_LINES) {
            throw new BusinessException("Hasta " + MAX_LINES + " productos por venta.");
        }
        List<ProductEntity> found = new ArrayList<>();
        List<BigDecimal> regular = new ArrayList<>();
        List<KioskPosService.OnlineLine> lines = new ArrayList<>();
        BigDecimal regularTotal = BigDecimal.ZERO;
        for (Item it : form.getItems()) {
            ProductEntity product = it.getProductId() == null ? null : products.findById(it.getProductId()).orElse(null);
            if (product == null) {
                throw new BusinessException("Elige el producto en cada renglón.");
            }
            BigDecimal price = it.getUnitPrice() != null ? it.getUnitPrice() : product.getSalePrice();
            if (price == null || price.signum() < 0) {
                throw new BusinessException("Falta el precio de " + product.getName() + ".");
            }
            if (saving && StoreCatalogService.usesSizes(product) && blankToNull(it.getSize()) == null) {
                throw new BusinessException("Falta la talla de " + product.getName() + ".");
            }
            // Venta en línea cobra en quetzales enteros, hacia arriba.
            price = com.fossiles.fossilescorebackend.application.util.OnlinePrice.up(price);
            BigDecimal qty = BigDecimal.valueOf(quantity(it));
            found.add(product);
            regular.add(price);
            regularTotal = regularTotal.add(price.multiply(qty));
            lines.add(new KioskPosService.OnlineLine(product.getId(), it.getColorId(), blankToNull(it.getSize()), qty, price));
        }
        KioskPosService.OnlineDiscount promo = kioskPos.estimateOnlinePromotion(lines, null, form.getPaymentMethod());
        List<BigDecimal> unit = new ArrayList<>();
        List<WaOnlineCodeService.Line> codeLines = new ArrayList<>();
        BigDecimal afterPromo = BigDecimal.ZERO;
        for (int i = 0; i < lines.size(); i++) {
            KioskPosService.OnlineLine line = lines.get(i);
            BigDecimal price = !promo.applies() ? regular.get(i)
                    : line.unitPrice().multiply(line.quantity()).subtract(promo.lineDiscounts().get(i)).max(BigDecimal.ZERO)
                    .divide(line.quantity(), 2, RoundingMode.HALF_UP);
            unit.add(price);
            afterPromo = afterPromo.add(price.multiply(line.quantity()));
            codeLines.add(new WaOnlineCodeService.Line(line.quantity(), regular.get(i), price,
                    kioskPos.acceptsDiscount(found.get(i))));
        }
        // El código es de quien escribe: se revisa con el celular del chat, no con el de entrega.
        String owner = customerPhone(contact);
        WaOnlineCodeService.Priced code = onlineCodes.price(codeLines, form.getCustomerCode(),
                blankToNull(owner) == null ? form.getPhone() : owner, saving);
        boolean promoStays = promo.applies() && (code == null || !code.replacedPromotion());
        List<BigDecimal> finalUnit = code == null ? unit : code.unitPrices();
        BigDecimal net = BigDecimal.ZERO;
        for (int i = 0; i < lines.size(); i++) {
            net = net.add(finalUnit.get(i).multiply(lines.get(i).quantity()));
        }
        return new Priced(found, regular, finalUnit, regularTotal, net, promoStays ? promo.promotionName() : null,
                promoStays ? regularTotal.subtract(afterPromo).max(BigDecimal.ZERO) : BigDecimal.ZERO, code);
    }

    private static Map<String, Object> view(Priced p, BigDecimal shipping) {
        List<Map<String, Object>> lines = new ArrayList<>();
        for (int i = 0; i < p.products().size(); i++) {
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("name", p.products().get(i).getName());
            l.put("regularPrice", p.regular().get(i));
            l.put("unitPrice", p.unit().get(i));
            lines.add(l);
        }
        WaOnlineCodeService.Priced code = p.code();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lines", lines);
        out.put("subtotal", p.regularTotal());
        out.put("promotionName", p.promotionName());
        out.put("promotionDiscount", p.promotionDiscount());
        out.put("codeStatus", code == null ? null : code.status());
        out.put("code", code == null ? null : code.code());
        out.put("codeMessage", code == null ? null : code.message());
        out.put("codeDiscount", code == null ? BigDecimal.ZERO : code.discount());
        out.put("shipping", shipping);
        out.put("total", p.net().add(shipping));
        return out;
    }

    // ------------------------------------------------------------------ utilidades

    /** Último mensaje de remarketing que recibió dentro de los días de atribución de Resultados, o null. */
    private Map<String, Object> origin(long contactId) {
        int days = Math.max(1, Math.min(90, settings.getInt(WaSettingsService.RESULTS_ATTRIBUTION_DAYS, 14)));
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT m.id, m.purpose, COALESCE(m.sent_at, m.created_at) AS sent_at, "
                        + "c.name AS campaign FROM wa_message m LEFT JOIN wa_campaign c ON c.id = m.campaign_id "
                        + "WHERE m.contact_id = ? AND m.direction = 'OUT' AND m.purpose IN ('REMARKETING', 'CAMPANA', 'CUMPLE') "
                        + "AND m.status IN ('ENVIADO', 'ENTREGADO', 'LEIDO') AND COALESCE(m.sent_at, m.created_at) >= ? "
                        + "ORDER BY COALESCE(m.sent_at, m.created_at) DESC LIMIT 1",
                contactId, Timestamp.valueOf(LocalDateTime.now().minusDays(days)));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static String note(OnlineSaleResponse sale, WaOnlineCodeService.Priced code, BigDecimal codeDiscount,
                               Map<String, Object> origin) {
        StringBuilder sb = new StringBuilder("🧾 Venta en línea n.º ").append(sale.getSaleNumber())
                .append(" · Q ").append(sale.getTotalAmount());
        if (code != null) {
            sb.append("\nCódigo ").append(code.code())
                    .append(codeDiscount.signum() > 0 ? ": −Q " + codeDiscount : " registrado, sin descuento");
        }
        if (origin != null) {
            sb.append("\nViene de: ").append(switch (String.valueOf(origin.get("purpose"))) {
                case "REMARKETING" -> "oferta de remarketing";
                case "CAMPANA" -> origin.get("campaign") == null ? "campaña" : "campaña «" + origin.get("campaign") + "»";
                default -> "felicitación de cumpleaños";
            });
        }
        return sb.toString();
    }

    /** «NAVIDAD + Código FOS-7K3P»: es lo que se ve como promoción en la venta. */
    private static String discountName(Priced p) {
        List<String> parts = new ArrayList<>();
        if (p.promotionName() != null) {
            parts.add(cut(p.promotionName(), 120));
        }
        if (p.code() != null && p.code().discount().signum() > 0) {
            parts.add("Código " + p.code().code());
        }
        return parts.isEmpty() ? null : String.join(" + ", parts);
    }

    private static String observations(SaleForm form, WaOnlineCodeService.Priced code) {
        List<String> parts = new ArrayList<>();
        if (blankToNull(form.getNotes()) != null) {
            parts.add(cut(form.getNotes().trim(), 1400));
        }
        if (code != null) {
            parts.add("Código de cliente " + code.code());
        }
        parts.add("Venta desde el chat");
        return String.join(" | ", parts);
    }

    /** Contra entrega Q30, lo demás Q15 (la regla de ventas en línea), salvo que el asesor ponga otro. */
    private static BigDecimal shipping(SaleForm form) throws BusinessException {
        if (form.getShippingCost() != null) {
            if (form.getShippingCost().signum() < 0) {
                throw new BusinessException("El envío no puede ser negativo.");
            }
            return form.getShippingCost().setScale(2, RoundingMode.HALF_UP);
        }
        boolean cod = form.getPaymentMethod() != null && form.getPaymentMethod().startsWith("CONTRA_ENTREGA");
        return new BigDecimal(cod ? "30.00" : "15.00");
    }

    private static int quantity(Item it) throws BusinessException {
        int n = it.getQuantity() == null ? 1 : it.getQuantity();
        if (n < 1 || n > 100) {
            throw new BusinessException("Revisa la cantidad de cada producto.");
        }
        return n;
    }

    private Map<String, Object> contact(long contactId) throws BusinessException {
        Map<String, Object> contact = store.contact(contactId);
        if (contact == null) {
            throw new BusinessException("Contacto no encontrado.");
        }
        return contact;
    }

    /** Celular de quien escribe; en Facebook e Instagram, el que dio en el chat (puede no haber). */
    private static String customerPhone(Map<String, Object> contact) {
        String phone = (String) contact.get("phone");
        return WaSocialClient.isSocial(phone) ? (String) contact.get("customer_phone") : phone;
    }

    private String defaultNetwork(Map<String, Object> contact) {
        String phone = String.valueOf(contact.get("phone"));
        if (phone.startsWith("fb:")) {
            return "FACEBOOK";
        }
        if (phone.startsWith("ig:")) {
            return "INSTAGRAM";
        }
        String channel = settings.get(WaSettingsService.ORDER_SOCIAL_NETWORK).trim();
        return channel.isEmpty() ? "WHATSAPP" : channel;
    }

    /** ¿Ya se corrió el script 10 (columnas nuevas de wa_order)? */
    private boolean ready() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_name = 'wa_order' "
                + "AND column_name IN ('source', 'created_by', 'origin_purpose', 'origin_message_id', 'customer_code', 'discount')",
                Integer.class);
        return n != null && n >= 6;
    }

    private static String json(SaleForm form) {
        try {
            return JSON.writeValueAsString(form);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private static String required(String value, String message) throws BusinessException {
        if (blankToNull(value) == null) {
            throw new BusinessException(message);
        }
        return value.trim();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
