package com.fossiles.fossilescorebackend.application.service.store;

import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderItem;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.QuoteLine;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.QuoteResponse;
import com.fossiles.fossilescorebackend.application.dto.store.StoreSiteDtos.PromotionNotice;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.KioskPosService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaOnlineCodeService;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductWebEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductWebRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Promoción del carrito de la página web. Usa las promociones marcadas «Venta en línea» con el mismo motor del POS,
 * calculadas sobre el precio normal del producto. Si el producto ya tiene descuento web, gana lo que deje el carrito
 * más barato: la promoción o el descuento web (no se suman). El código de cliente se aplica después, con las reglas del
 * kiosco (Marketing > WhatsApp > Kioscos).
 */
@Service
@RequiredArgsConstructor
public class StorePromotionService {

    private final KioskPosService kioskPosService;
    private final ProductRepository productRepository;
    private final ProductWebRepository productWebRepository;
    private final WaOnlineCodeService onlineCodes;

    /** Promociones en línea que aplican ahora, para anunciarlas en la barra de la página. */
    public List<PromotionNotice> currentPromotions() {
        return kioskPosService.getOnlinePromotionNotices().stream()
                .map(p -> PromotionNotice.builder()
                        .name(p.name())
                        .endDate(p.endDate() == null ? null : p.endDate().toString())
                        .paymentMethods(p.paymentMethods())
                        .build())
                .toList();
    }

    @Transactional(readOnly = true)
    public QuoteResponse quote(List<OrderItem> items, String paymentMethod, String customerCode, String phone) {
        List<Long> ids = items.stream().map(OrderItem::getProductId).distinct().toList();
        Map<Long, ProductEntity> products = new HashMap<>();
        productRepository.findAllById(ids).forEach(p -> products.put(p.getId(), p));
        Map<Long, ProductWebEntity> webs = productWebRepository.findByProductIdIn(ids).stream()
                .collect(Collectors.toMap(ProductWebEntity::getProductId, Function.identity(), (a, b) -> a));

        List<KioskPosService.OnlineLine> lines = new ArrayList<>();
        List<BigDecimal> webPrices = new ArrayList<>();
        BigDecimal webTotal = BigDecimal.ZERO;
        BigDecimal regularTotal = BigDecimal.ZERO;
        for (OrderItem item : items) {
            ProductEntity product = products.get(item.getProductId());
            ProductWebEntity web = webs.get(item.getProductId());
            if (product == null || web == null || !StoreCatalogService.isSellable(product)) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "El producto " + item.getProductId() + " no está disponible en la tienda.");
            }
            BigDecimal qty = BigDecimal.valueOf(item.getQuantity() == null ? 1 : item.getQuantity());
            BigDecimal regular = com.fossiles.fossilescorebackend.application.util.OnlinePrice.up(product.getSalePrice());
            // Precio que muestra la página: con descuento web u oferta; sin ninguno, el precio normal.
            BigDecimal offer = StoreCatalogService.storePrice(product, web);
            BigDecimal webPrice = offer != null ? offer : StoreCatalogService.currentPrice(product);
            lines.add(new KioskPosService.OnlineLine(product.getId(), item.getColorId(), item.getSize(), qty, regular));
            webPrices.add(webPrice);
            webTotal = webTotal.add(webPrice.multiply(qty));
            regularTotal = regularTotal.add(regular.multiply(qty));
        }

        KioskPosService.OnlineDiscount promo;
        try {
            promo = kioskPosService.estimateOnlinePromotion(lines, null, paymentMethod);
        } catch (BusinessException e) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage());
        }
        boolean usePromo = promo.applies() && regularTotal.subtract(promo.discountAmount()).compareTo(webTotal) < 0;

        List<QuoteLine> out = new ArrayList<>();
        List<WaOnlineCodeService.Line> codeLines = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            KioskPosService.OnlineLine line = lines.get(i);
            BigDecimal unit = webPrices.get(i);
            String note = null;
            if (usePromo) {
                BigDecimal lineTotal = line.unitPrice().multiply(line.quantity()).subtract(promo.lineDiscounts().get(i));
                unit = lineTotal.max(BigDecimal.ZERO).divide(line.quantity(), 2, RoundingMode.HALF_UP);
                note = promo.lineNotes().get(i);
            }
            unit = com.fossiles.fossilescorebackend.application.util.OnlinePrice.up(unit);
            out.add(QuoteLine.builder().index(i).unitPrice(unit).note(note).build());
            codeLines.add(new WaOnlineCodeService.Line(line.quantity(), line.unitPrice(), unit,
                    kioskPosService.acceptsDiscount(products.get(line.productId()))));
        }
        WaOnlineCodeService.Priced code = onlineCodes.price(codeLines, customerCode, phone, false);
        if (code != null) {
            for (int i = 0; i < out.size(); i++) {
                out.get(i).setUnitPrice(code.unitPrices().get(i));
            }
            usePromo = usePromo && !code.replacedPromotion();
        }
        return QuoteResponse.builder()
                .promotionName(usePromo ? promo.promotionName() : null)
                .promotionDiscount(usePromo ? promo.discountAmount() : BigDecimal.ZERO.setScale(2))
                .codeStatus(code == null ? null : code.status())
                // A la página no se le cuenta de quién es un código que no coincide con el celular.
                .customerCode(code == null || WaOnlineCodeService.INVALID.equals(code.status()) ? null : code.code())
                .codeDiscount(code == null ? null : code.discount())
                .lines(out)
                .build();
    }
}
