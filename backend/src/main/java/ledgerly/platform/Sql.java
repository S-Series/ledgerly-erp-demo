package ledgerly.platform;

import java.util.Collections;

public final class Sql {
	private Sql() {}

	/** {@code "?, ?, ?"} for an IN list of {@code count} values. */
	public static String placeholders(int count) {
		return String.join(", ", Collections.nCopies(count, "?"));
	}
}
