package com.fossiles.fossilescorebackend.application.service.whatsapp;

/**
 * Clasifica los errores de Meta al enviar. Meta no entrega a algunos números por motivos que no se arreglan reintentando:
 * - «Message undeliverable» (131026): el número no tiene WhatsApp activo o está mal escrito.
 * - Experimento de Meta (131049 o texto «experiment»): Meta retiene la plantilla de marketing a un grupo aleatorio de números.
 * - El cliente pidió no recibir marketing (131050).
 */
public final class WaMetaErrors {

    /** Marca al inicio del error: el reintento manual no lo vuelve a encolar. */
    public static final String NO_RETRY = "[NO_REINTENTAR]";
    /** Etiqueta del contacto cuando el número no recibe WhatsApp. Se quita si vuelve a escribir. */
    public static final String TAG_NO_WHATSAPP = "NO_WHATSAPP";

    private WaMetaErrors() {
    }

    public static boolean undeliverable(String error) {
        return error != null && (error.contains("131026") || error.toLowerCase().contains("message undeliverable"));
    }

    public static boolean experimentOrOptOut(String error) {
        if (error == null) {
            return false;
        }
        String lower = error.toLowerCase();
        return lower.contains("experiment") || error.contains("131049") || error.contains("131050");
    }

    /** Errores que no conviene reintentar ni mandar como texto de respaldo. */
    public static boolean permanent(String error) {
        return undeliverable(error) || experimentOrOptOut(error);
    }

    /** Texto que se guarda en la bitácora; con la marca el reintento manual queda bloqueado. */
    public static String forStorage(String error) {
        return experimentOrOptOut(error) ? NO_RETRY + " " + error : error;
    }
}
