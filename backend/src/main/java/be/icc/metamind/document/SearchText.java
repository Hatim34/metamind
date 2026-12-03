package be.icc.metamind.document;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Forme commune du texte indexe et des recherches : minuscules, sans accents, mots separes
 * par une seule espace. « École » et « ecole » se retrouvent ainsi, des deux cotes.
 */
public final class SearchText {
	/** En dessous, un terme correspond a presque tous les documents (« x » en trouvait 97). */
	public static final int MIN_TERM_LENGTH = 2;

	private SearchText() {
	}

	public static String normalize(String value) {
		if (value == null || value.isBlank()) {
			return "";
		}
		String withoutAccents = Normalizer.normalize(value, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
		return withoutAccents.toLowerCase(Locale.ROOT)
				.replace("œ", "oe").replace("æ", "ae").replace("ß", "ss").replace('ø', 'o').replace('ł', 'l')
				.replaceAll("[^\\p{L}\\p{N}]+", " ")
				.trim();
	}

	/** Mots de la recherche, sans doublon ; chacun doit etre present, dans n'importe quel ordre. */
	public static List<String> terms(String query) {
		String normalized = normalize(query);
		if (normalized.isEmpty()) {
			return List.of();
		}
		return Arrays.stream(normalized.split(" "))
				.filter(term -> term.length() >= MIN_TERM_LENGTH)
				.distinct()
				.toList();
	}
}
