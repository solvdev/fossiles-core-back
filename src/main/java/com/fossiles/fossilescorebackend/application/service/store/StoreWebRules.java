package com.fossiles.fossilescorebackend.application.service.store;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reglas compartidas del gestor de la tienda en línea: videos, enlaces, fotos y descuento web.
 * La página arma el iframe solo con lo que sale de aquí: nunca se guarda HTML pegado por el usuario.
 */
public final class StoreWebRules {

    private static final Pattern IFRAME_SRC = Pattern.compile("src\\s*=\\s*[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern YOUTUBE = Pattern.compile(
            "^https?://(?:www\\.|m\\.)?(?:youtube\\.com/(?:watch\\?(?:.*&)?v=|embed/|shorts/|live/)|youtube-nocookie\\.com/embed/|youtu\\.be/)([A-Za-z0-9_-]{11})(?:[?&#/].*)?$");
    private static final Pattern VIMEO = Pattern.compile(
            "^https?://(?:www\\.)?(?:vimeo\\.com/|player\\.vimeo\\.com/video/)(\\d{4,12})(?:[?&#/].*)?$");
    /** Fotos: subidas a S3 (https) o de la propia página (/img/...). */
    private static final Pattern IMAGE = Pattern.compile("^(https://[^\\s\"'<>]+|/img/[A-Za-z0-9 ._/()-]+)$");
    /** Enlaces del carrusel: una página de la tienda (/damas/bolsos) o una dirección https. */
    private static final Pattern LINK = Pattern.compile("^(/[A-Za-z0-9._~/?=&%#-]*|https://[^\\s\"'<>]+)$");

    private StoreWebRules() {
    }

    /**
     * Acepta el enlace de YouTube o Vimeo, o el iframe completo que da «Compartir > Insertar», y devuelve
     * el enlace de inserción. Vacío = sin video. Otro sitio o formato = IllegalArgumentException.
     */
    public static String normalizeVideo(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        if (value.startsWith("<")) {
            Matcher src = IFRAME_SRC.matcher(value);
            if (!src.find()) {
                throw new IllegalArgumentException("No se encontró el enlace del video dentro del iframe.");
            }
            value = src.group(1).trim();
        }
        if (value.startsWith("//")) {
            value = "https:" + value;
        }
        Matcher yt = YOUTUBE.matcher(value);
        if (yt.matches()) {
            return "https://www.youtube-nocookie.com/embed/" + yt.group(1);
        }
        Matcher vimeo = VIMEO.matcher(value);
        if (vimeo.matches()) {
            return "https://player.vimeo.com/video/" + vimeo.group(1);
        }
        throw new IllegalArgumentException("El video debe ser de YouTube o Vimeo (enlace o iframe).");
    }

    public static boolean isImageUrl(String url) {
        return url != null && url.length() <= 500 && IMAGE.matcher(url).matches() && !url.contains("..");
    }

    public static boolean isLink(String url) {
        return url != null && url.length() <= 300 && LINK.matcher(url).matches() && !url.startsWith("//");
    }

    /** Precio con descuento web, redondeado hacia arriba al quetzal como en la página vieja. Null si no aplica. */
    public static BigDecimal webPrice(BigDecimal price, BigDecimal discountPercent) {
        if (price == null || discountPercent == null || discountPercent.signum() <= 0) {
            return null;
        }
        BigDecimal factor = BigDecimal.ONE.subtract(discountPercent.movePointLeft(2));
        BigDecimal result = price.multiply(factor).setScale(0, RoundingMode.CEILING);
        return result.compareTo(price) < 0 && result.signum() > 0 ? result.setScale(2, RoundingMode.UNNECESSARY) : null;
    }
}
