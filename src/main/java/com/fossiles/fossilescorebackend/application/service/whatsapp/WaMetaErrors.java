package com.fossiles.fossilescorebackend.application.service.whatsapp;

import java.util.Locale;

/**
 * Clasifica los errores de Meta. Casi todos llegan por el webhook de estados (el envío sale bien y minutos después Meta
 * avisa «failed»), así que se aplica tanto ahí como en la respuesta directa del envío.
 * - 131026 «Message undeliverable»: Meta no pudo entregar; lo usual es un número sin WhatsApp o con la app muy vieja.
 * - 130472 «User's number is part of an experiment»: Meta retiene las plantillas de marketing a un grupo de números.
 * - 131050: el cliente pidió en WhatsApp no recibir marketing de este negocio.
 * - 131049: Meta no entregó la promoción por su límite de marketing por persona; se puede reintentar más adelante.
 */
public final class WaMetaErrors {

    /** Marca al inicio del error: el reintento manual no lo vuelve a encolar. */
    public static final String NO_RETRY = "[NO_REINTENTAR]";
    /** Etiqueta del contacto al que Meta no pudo entregar. Se quita si vuelve a escribir. */
    public static final String TAG_NO_WHATSAPP = "NO_WHATSAPP";

    private WaMetaErrors() {
    }

    public static boolean undeliverable(String error) {
        return error != null && (error.contains("131026") || lower(error).contains("message undeliverable"));
    }

    public static boolean experiment(String error) {
        return error != null && (error.contains("130472") || lower(error).contains("part of an experiment"));
    }

    public static boolean marketingOptOut(String error) {
        return error != null && error.contains("131050");
    }

    /** Reintentar no cambia nada: Meta no se lo entregará a este número. */
    public static boolean noRetry(String error) {
        return experiment(error) || marketingOptOut(error);
    }

    /** Errores en los que tampoco sirve mandar el mismo contenido como texto de respaldo. */
    public static boolean permanent(String error) {
        return undeliverable(error) || noRetry(error);
    }

    /** Texto que se guarda en la bitácora; con la marca el reintento manual queda bloqueado. */
    public static String forStorage(String error) {
        return noRetry(error) && !error.contains(NO_RETRY) ? NO_RETRY + " " + error : error;
    }

    private static String lower(String v) {
        return v.toLowerCase(Locale.ROOT);
    }
}
