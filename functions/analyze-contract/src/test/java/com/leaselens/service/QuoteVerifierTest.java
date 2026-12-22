package com.leaselens.service;

import com.leaselens.model.AnalysisResult;
import com.leaselens.model.Finding;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuoteVerifierTest {

    private static final String CONTRACT = """
            GARANTIA
            Seguro de alquiler de una aseguradora ficticia. Depósito de 3 meses.

            REPARACIONES
            Quedan a cargo del arrendador: pintura exterior, limpieza del tanque y revision anual \
            del calefon y de los equipos instalados (bombas y portones automaticos, etc.).

            SERVICIOS
            El arrendador no responde por interrupciones de los servicios del inmueble.
            """;

    private static Finding verify(String quote) {
        Finding finding = new Finding("red", quote, "x", "y", "z");
        QuoteVerifier.verify(CONTRACT, new AnalysisResult("s", List.of(finding)));
        if (!finding.getClauseQuote().isEmpty()) {
            assertTrue(CONTRACT.contains(finding.getClauseQuote()), finding.getClauseQuote());
        }
        return finding;
    }

    @Test
    void repairsALostPlural() {
        assertEquals("del calefon y de los equipos instalados (bombas y portones automaticos, etc.).",
                verify("del calefon y de los equipos instalados (bombas y portones automatico, etc.).")
                        .getClauseQuote());
    }

    @Test
    void repairsAColonAddedAfterAHeading() {
        assertEquals("GARANTIA\nSeguro de alquiler de una aseguradora ficticia.",
                verify("Garantía: Seguro de alquiler de una aseguradora ficticia.").getClauseQuote());
    }

    @Test
    void quotesTheWholeStretchOfAnElidedQuote() {
        assertEquals("Seguro de alquiler de una aseguradora ficticia. Depósito de 3 meses.",
                verify("Seguro de alquiler... Depósito de 3 meses.").getClauseQuote());
    }

    @Test
    void removesAndFlagsWhatIsNotInTheContract() {
        Finding finding = verify("El inquilino pierde el depósito si recibe visitas nocturnas.");

        assertEquals("", finding.getClauseQuote());
        assertTrue(finding.isQuoteUnverified());
    }

    @Test
    void neverRepairsAChangedNumberOrNegation() {
        assertTrue(verify("Seguro de alquiler de una aseguradora ficticia. Depósito de 8 meses.")
                .isQuoteUnverified());
        assertTrue(verify("El arrendador responde por interrupciones de los servicios del inmueble.")
                .isQuoteUnverified());
    }

    @Test
    void neverRepairsANumberInWordsOrALessCommonNegation() {
        String contract = "El arrendatario entrega en garantia el equivalente a seis meses de alquiler vigente. "
                + "El arrendador jamas respondera por los danos que sufra el mobiliario del inquilino.";
        for (String altered : List.of(
                "El arrendatario entrega en garantía el equivalente a tres meses de alquiler vigente.",
                "El arrendador respondera por los danos que sufra el mobiliario del inquilino.")) {
            Finding finding = new Finding("red", altered, "x", "y", "z");
            QuoteVerifier.verify(contract, new AnalysisResult("s", List.of(finding)));
            assertTrue(finding.isQuoteUnverified(), altered);
        }
        // The same words with only the spelling off are still repaired.
        Finding close = new Finding("red",
                "el arrendatario entrega en garantía el equivalente a seis meses de alquiler", "x", "y", "z");
        QuoteVerifier.verify(contract, new AnalysisResult("s", List.of(close)));
        assertEquals("El arrendatario entrega en garantia el equivalente a seis meses de alquiler",
                close.getClauseQuote());
    }

    @Test
    void countsExactRepairedAndRemovedAndSkipsAbsentClauses() {
        AnalysisResult result = new AnalysisResult("s", List.of(
                new Finding("red", "Depósito de 3 meses.", "a", "b", "c"),
                new Finding("red", "deposito de 3 meses", "a", "b", "c"),
                new Finding("red", "algo inventado por completo", "a", "b", "c"),
                new Finding("red", "", "ausente en el contrato", "b", "c")));

        assertEquals(new QuoteVerifier.Report(1, 1, 1), QuoteVerifier.verify(CONTRACT, result));
    }
}
