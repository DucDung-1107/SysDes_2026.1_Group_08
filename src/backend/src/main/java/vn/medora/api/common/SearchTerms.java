package vn.medora.api.common;

import java.text.Normalizer;
import static vn.medora.api.common.ApiSupport.bad;

/** Bound person searches consistently by Unicode code points after NFC normalization. */
public final class SearchTerms {
    private SearchTerms() { }

    /** Match our accent-folded search terms against existing NFC names, without a DB extension. */
    public static String foldedColumn(String column) {
        if (!column.matches("[a-z_]+\\.[a-z_]+")) { throw new IllegalArgumentException("Expected a SQL column"); }
        return "btrim(regexp_replace(lower(regexp_replace(translate(normalize(" + column
            + ",NFD),'Đđ','Dd'),U&'[\\0300-\\036f]','','g')),'[[:space:]]+',' ','g'))";
    }

    public static String prepare(String value, int maximum) {
        return prepare(value, 2, maximum);
    }
    public static String prepare(String value, int minimum, int maximum) {
        if (value == null || value.isBlank()) { return ""; }
        if (value.length() > maximum * 4) { throw bad("SEARCH_TOO_LONG"); }
        if (value.codePoints().anyMatch(point -> point == 0
            || point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE)) {
            throw bad("INVALID_INPUT");
        }
        String text = Normalizer.normalize(value.strip(), Normalizer.Form.NFC);
        int length = text.codePointCount(0, text.length());
        if (length < minimum) { throw bad("SEARCH_TOO_SHORT"); }
        if (length > maximum) { throw bad("SEARCH_TOO_LONG"); }
        return text;
    }
}
