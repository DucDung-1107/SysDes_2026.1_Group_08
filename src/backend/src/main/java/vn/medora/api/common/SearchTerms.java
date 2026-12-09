package vn.medora.api.common;

import java.text.Normalizer;
import static vn.medora.api.common.ApiSupport.bad;

/** Bound person searches consistently by Unicode code points after NFC normalization. */
public final class SearchTerms {
    private SearchTerms() { }

    public static String prepare(String value, int maximum) {
        if (value == null || value.isBlank()) { return ""; }
        if (value.length() > maximum * 4) { throw bad("SEARCH_TOO_LONG"); }
        String text = Normalizer.normalize(value.strip(), Normalizer.Form.NFC);
        int length = text.codePointCount(0, text.length());
        if (length < 2) { throw bad("SEARCH_TOO_SHORT"); }
        if (length > maximum) { throw bad("SEARCH_TOO_LONG"); }
        return text;
    }
}
