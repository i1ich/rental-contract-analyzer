package com.leaselens.service;

import com.leaselens.model.AnalysisResult;
import com.leaselens.model.Finding;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Makes every delivered {@code clauseQuote} an exact substring of the contract, whatever the model
 * did to it. Models copy almost-verbatim: a plural lost, a colon added after a heading, two
 * passages joined with "...". Such a quote is replaced by the passage of the contract it came from.
 * One that can't be traced to the contract is removed and the finding is flagged
 * {@code quoteUnverified} — never shown as if it were the contract's words.
 *
 * <p>Matching is on words, ignoring case, accents and punctuation. A near match is accepted only if
 * at most {@link #MAX_ERROR_RATE} of the words differ and the numbers (in digits or in words) and
 * negations are the same: "8 meses" must not be repaired into "3 meses", "seis meses" into "tres
 * meses", nor "responde" into "no responde".
 */
public final class QuoteVerifier {

    private static final double MAX_ERROR_RATE = 0.15;
    /** Shorter passages have too little to go on: they must match word for word. */
    private static final int MIN_WORDS_FOR_FUZZY = 5;
    /** Passages of an elided quote further apart than this are not one quotation. */
    private static final int MAX_JOINED_CHARS = 600;

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{M}\\p{N}]+");
    private static final Pattern ELLIPSIS = Pattern.compile("\\[?(?:\\.{3,}|…)\\]?");
    // Both sets hold folded words (lower case, no accents), the form words() produces.
    private static final Set<String> NEGATIONS = Set.of("no", "sin", "ni", "nunca", "tampoco", "jamas",
            "nadie", "nada", "ningun", "ninguno", "ninguna");
    /**
     * "un", "una" and "uno" are left out: they are usually articles, and "un mes" against "dos meses"
     * already differs in "dos". "treinta y uno" is covered by "treinta".
     */
    private static final Set<String> NUMBER_WORDS = Set.of("cero", "dos", "tres", "cuatro", "cinco", "seis",
            "siete", "ocho", "nueve", "diez", "once", "doce", "trece", "catorce", "quince", "dieciseis",
            "diecisiete", "dieciocho", "diecinueve", "veinte", "veintiun", "veintiuno", "veintiuna",
            "veintidos", "veintitres", "veinticuatro", "veinticinco", "veintiseis", "veintisiete",
            "veintiocho", "veintinueve", "treinta", "cuarenta", "cincuenta", "sesenta", "setenta",
            "ochenta", "noventa", "cien", "ciento", "doscientos", "doscientas", "trescientos",
            "trescientas", "cuatrocientos", "cuatrocientas", "quinientos", "quinientas", "seiscientos",
            "seiscientas", "setecientos", "setecientas", "ochocientos", "ochocientas", "novecientos",
            "novecientas", "mil", "millon", "millones", "medio", "media", "mitad", "tercio", "doble",
            "triple", "primer", "primero", "primera", "segundo", "segunda", "tercer", "tercero",
            "tercera", "cuarto", "cuarta", "quinto", "quinta", "sexto", "sexta", "septimo", "septima",
            "octavo", "octava", "noveno", "novena", "decimo", "decima");

    /** What happened to the quotes of one analysis. {@code exact} were already verbatim. */
    public record Report(int exact, int repaired, int removed) {}

    private record Word(String text, int start, int end) {}

    private record Span(int start, int end) {}

    private QuoteVerifier() {}

    /** Verifies and rewrites the quotes of {@code result} in place. */
    public static Report verify(String contractText, AnalysisResult result) {
        int exact = 0;
        int repaired = 0;
        int removed = 0;
        if (result.getFindings() == null) return new Report(0, 0, 0);
        List<Word> contract = words(contractText);
        for (Finding finding : result.getFindings()) {
            String quote = finding.getClauseQuote();
            if (quote == null || quote.isBlank()) continue;
            if (contractText.contains(quote)) {
                exact++;
                continue;
            }
            String found = locate(contractText, contract, quote);
            if (found == null) {
                finding.setClauseQuote("");
                finding.setQuoteUnverified(true);
                removed++;
            } else {
                finding.setClauseQuote(found);
                repaired++;
            }
        }
        return new Report(exact, repaired, removed);
    }

    /** The exact contract text the quote was taken from, or null. */
    private static String locate(String text, List<Word> contract, String quote) {
        List<Span> spans = new ArrayList<>();
        for (String part : ELLIPSIS.split(quote)) {
            List<Word> wanted = words(part);
            if (wanted.isEmpty()) continue;
            Span span = match(contract, wanted);
            // One untraceable passage taints the whole quote.
            if (span == null) return null;
            spans.add(span);
        }
        if (spans.isEmpty()) return null;

        Span joined = spans.get(0);
        for (Span next : spans.subList(1, spans.size())) {
            // In order and close together: quote the whole stretch, omitted words included.
            if (next.start() < joined.end() || next.end() - joined.start() > MAX_JOINED_CHARS) {
                joined = null;
                break;
            }
            joined = new Span(joined.start(), next.end());
        }
        if (joined == null) {
            joined = spans.stream()
                    .max((a, b) -> Integer.compare(a.end() - a.start(), b.end() - b.start()))
                    .orElseThrow();
        }
        int end = joined.end();
        while (end < text.length() && ".,;:)»\"”%".indexOf(text.charAt(end)) >= 0) end++;
        int start = joined.start();
        while (start > 0 && "(«\"“$".indexOf(text.charAt(start - 1)) >= 0) start--;
        return text.substring(start, end);
    }

    /** Best word-level edit-distance match of {@code wanted} anywhere inside {@code contract}. */
    private static Span match(List<Word> contract, List<Word> wanted) {
        int n = wanted.size();
        int m = contract.size();
        // cost[j] / from[j]: cheapest alignment of the first i wanted words ending at contract word j,
        // and the contract index it starts at. Starting anywhere is free.
        int[] cost = new int[m + 1];
        int[] from = new int[m + 1];
        for (int j = 0; j <= m; j++) from[j] = j;
        for (int i = 1; i <= n; i++) {
            int[] nextCost = new int[m + 1];
            int[] nextFrom = new int[m + 1];
            nextCost[0] = i;
            for (int j = 1; j <= m; j++) {
                int best = cost[j - 1] + (wanted.get(i - 1).text().equals(contract.get(j - 1).text()) ? 0 : 1);
                int start = from[j - 1];
                if (cost[j] + 1 < best) {
                    best = cost[j] + 1;
                    start = from[j];
                }
                if (nextCost[j - 1] + 1 < best) {
                    best = nextCost[j - 1] + 1;
                    start = nextFrom[j - 1];
                }
                nextCost[j] = best;
                nextFrom[j] = start;
            }
            cost = nextCost;
            from = nextFrom;
        }

        int allowed = n < MIN_WORDS_FOR_FUZZY ? 0 : Math.max(1, (int) (n * MAX_ERROR_RATE));
        Span bestSpan = null;
        int bestCost = allowed + 1;
        for (int j = 1; j <= m; j++) {
            if (cost[j] >= bestCost || from[j] >= j) continue;
            List<Word> window = contract.subList(from[j], j);
            if (!sameNumbersAndNegations(wanted, window)) continue;
            bestCost = cost[j];
            bestSpan = new Span(window.get(0).start(), window.get(window.size() - 1).end());
        }
        return bestSpan;
    }

    private static boolean sameNumbersAndNegations(List<Word> a, List<Word> b) {
        return critical(a).equals(critical(b));
    }

    private static List<String> critical(List<Word> words) {
        return words.stream().map(Word::text)
                .filter(w -> NEGATIONS.contains(w) || NUMBER_WORDS.contains(w)
                        || w.chars().anyMatch(Character::isDigit))
                .toList();
    }

    private static List<Word> words(String text) {
        List<Word> words = new ArrayList<>();
        Matcher m = WORD.matcher(text);
        while (m.find()) {
            String folded = Normalizer.normalize(m.group(), Normalizer.Form.NFD)
                    .replaceAll("\\p{M}+", "")
                    .toLowerCase(Locale.ROOT);
            words.add(new Word(folded, m.start(), m.end()));
        }
        return words;
    }
}
