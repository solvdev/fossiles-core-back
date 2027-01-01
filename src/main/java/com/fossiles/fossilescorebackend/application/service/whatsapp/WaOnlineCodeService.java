package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.event.OnlineSaleDeletedEvent;
import com.fossiles.fossilescorebackend.application.event.OnlineSaleStateChangedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * Código de cliente en venta en línea (chat de WhatsApp y página web). Mismas reglas que el cobro del kiosco: si el
 * código se combina con promociones, descuenta sobre lo que queda después de ellas; si no, gana el que dé más. Un
 * código válido sin descuento vigente igual se registra con la venta para medir el remarketing.
 */
@Service
@RequiredArgsConstructor
public class WaOnlineCodeService {

    public static final String APPLIED = "APPLIED";
    /** El código es del cliente, pero hoy no descuenta: solo se registra. */
    public static final String REGISTERED = "REGISTERED";
    /** La promoción da más y no se combinan: el código se registra y su descuento queda para otra compra. */
    public static final String PROMO_BETTER = "PROMO_BETTER";
    /** No existe o es de otro celular. */
    public static final String INVALID = "INVALID";

    private final WaCustomerCodeService codes;
    private final JdbcTemplate jdbc;

    /** regular = precio normal; current = precio con la promoción u oferta que ya trae; eligible = acepta descuento. */
    public record Line(BigDecimal quantity, BigDecimal regular, BigDecimal current, boolean eligible) {
    }

    /** discount = lo que descuenta el código; replacedPromotion = el código sustituyó a la promoción. */
    public record Priced(String status, String code, String message, BigDecimal discount, boolean replacedPromotion,
                         List<BigDecimal> unitPrices, WaCustomerCodeService.OnlineQuote quote) {
    }

    /** Precio final de cada línea con el código, o null si no se escribió código. */
    public Priced price(List<Line> lines, String code, String phone, boolean lock) {
        if (code == null || code.isBlank()) {
            return null;
        }
        List<BigDecimal> currentPrices = lines.stream().map(Line::current).toList();
        BigDecimal currentTotal = total(lines, false, false);
        BigDecimal previous = total(lines, true, false).subtract(currentTotal).max(BigDecimal.ZERO);
        boolean overRegular = previous.signum() > 0 && !codes.combinesWithPromos();

        WaCustomerCodeService.OnlineQuote online =
                codes.quoteOnline(code, phone, total(lines, overRegular, true), currentTotal, lock);
        WaCustomerCodeService.Quote q = online.quote();
        if (!online.known()) {
            return new Priced(INVALID, q.code(), q.message(), BigDecimal.ZERO, false, currentPrices, online);
        }
        if (!q.applies()) {
            return new Priced(REGISTERED, q.code(), q.message(), BigDecimal.ZERO, false, currentPrices, online);
        }
        if (overRegular && q.discount().compareTo(previous) <= 0) {
            return new Priced(PROMO_BETTER, q.code(), "La promoción de esta compra da más descuento (Q "
                    + previous.setScale(2, RoundingMode.HALF_UP)
                    + "): el código se registra y su descuento queda para otra compra.",
                    BigDecimal.ZERO, false, currentPrices, online);
        }
        List<BigDecimal> prices = distribute(lines, q.discount(), overRegular);
        BigDecimal after = BigDecimal.ZERO;
        for (int i = 0; i < lines.size(); i++) {
            after = after.add(prices.get(i).multiply(lines.get(i).quantity()));
        }
        // El precio por unidad va a centavos: el descuento real es la diferencia que de verdad paga de menos.
        BigDecimal discount = (overRegular ? total(lines, true, false) : currentTotal).subtract(after)
                .max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        return new Priced(APPLIED, q.code(), q.message(), discount, overRegular, prices, online);
    }

    private static BigDecimal total(List<Line> lines, boolean regular, boolean onlyEligible) {
        return lines.stream().filter(l -> !onlyEligible || l.eligible())
                .map(l -> (regular ? l.regular() : l.current()).multiply(l.quantity()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** Reparte el descuento entre las líneas que lo aceptan, en proporción a su monto. */
    static List<BigDecimal> distribute(List<Line> lines, BigDecimal discount, boolean overRegular) {
        BigDecimal base = total(lines, overRegular, true);
        int last = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).eligible()) {
                last = i;
            }
        }
        BigDecimal assigned = BigDecimal.ZERO;
        List<BigDecimal> prices = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            Line line = lines.get(i);
            if (!line.eligible() || base.signum() <= 0) {
                prices.add(line.current().setScale(2, RoundingMode.HALF_UP));
                continue;
            }
            BigDecimal amount = (overRegular ? line.regular() : line.current()).multiply(line.quantity());
            BigDecimal share = (i == last ? discount.subtract(assigned)
                    : discount.multiply(amount).divide(base, 2, RoundingMode.HALF_UP)).max(BigDecimal.ZERO).min(amount);
            assigned = assigned.add(share);
            // Venta en línea cobra en quetzales enteros, hacia arriba: el descuento real es lo que de verdad paga de menos.
            prices.add(com.fossiles.fossilescorebackend.application.util.OnlinePrice.up(amount.subtract(share).divide(line.quantity(), 2, RoundingMode.HALF_UP)));
        }
        return prices;
    }

    // ------------------------------------------------------------------ página web

    /**
     * Liga el código a la venta que creó un pedido de la página. El pedido ya está cobrado con su descuento: se registra
     * lo que se descontó aunque el código haya vencido mientras tanto. Va aparte de la venta: si falla, la venta queda.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void registerStoreOrder(long saleId, String saleNumber, String code, String phone, BigDecimal discount) {
        BigDecimal given = discount == null ? BigDecimal.ZERO : discount;
        List<BigDecimal> totals = jdbc.queryForList("SELECT COALESCE(total_amount, 0) FROM online_sale WHERE id = ?",
                BigDecimal.class, saleId);
        if (totals.isEmpty()) {
            return;
        }
        BigDecimal before = totals.get(0).add(given);
        codes.registerOnline(codes.quoteOnline(code, phone, before, before, true), saleId, saleNumber, totals.get(0), given, null);
    }

    // ------------------------------------------------------------------ ventas anuladas o eliminadas

    /** Venta anulada, cancelada o devuelta (desde Ventas en línea o desde el libro): el código vuelve a servir. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void revertClosedSales(OnlineSaleStateChangedEvent event) {
        for (Long saleId : event.saleIds()) {
            List<String> closed = jdbc.queryForList("SELECT status FROM online_sale WHERE id = ? "
                    + "AND status IN ('ANULADA', 'CANCELADO', 'DEVOLUCION')", String.class, saleId);
            if (!closed.isEmpty()) {
                codes.revertSale(WaCustomerCodeService.CH_ONLINE, saleId, "Venta en línea " + closed.get(0));
            }
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void revertDeletedSale(OnlineSaleDeletedEvent event) {
        codes.revertSale(WaCustomerCodeService.CH_ONLINE, event.saleId(), "Venta en línea eliminada");
    }
}
