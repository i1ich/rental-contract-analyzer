package com.leaselens.service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Server-side half of the consent to send the contract to AI providers abroad (Ley 18.331 art. 23;
 * see {@code TransferConsent.tsx} for the legal reasoning).
 *
 * <p>Separate from {@link DisclaimerGate} because it is a different act with a different legal
 * basis: accepting the disclaimer says nothing about the transfer. Like the disclaimer it is per
 * request, and checked before any database write, upload URL or model spend.
 */
public final class TransferConsentGate {

    /** Machine-readable error code returned in the 400 body. */
    public static final String ERROR_CODE = "TRANSFER_CONSENT_REQUIRED";

    private TransferConsentGate() {
    }

    /** True only for an explicit {@code true}. */
    public static boolean isGiven(Boolean transferConsent) {
        return Boolean.TRUE.equals(transferConsent);
    }

    /** The 400 body every gated endpoint ({@code /analyze}, {@code /upload-url}) answers with. */
    public static Map<String, Object> rejectionBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "Para analizar un contrato tenés que aceptar que se envíe a proveedores de "
                + "inteligencia artificial en Estados Unidos. Si ya lo aceptaste, recargá la página.");
        body.put("code", ERROR_CODE);
        return body;
    }
}
