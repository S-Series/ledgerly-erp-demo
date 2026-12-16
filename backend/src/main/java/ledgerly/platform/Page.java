package ledgerly.platform;

import java.util.List;
import java.util.function.Function;

/**
 * One page of a keyset-paginated list. {@code nextCursor} is null on the last page; otherwise the
 * caller sends it back to continue after the last row it saw, however the data changed meanwhile.
 */
public record Page<T>(List<T> items, String nextCursor) {
	public static final int MAX_LIMIT = 200;

	public static int clamp(int limit) {
		return Math.max(1, Math.min(limit, MAX_LIMIT));
	}

	/** Expects up to {@code limit + 1} rows: the extra row only tells whether another page exists. */
	public static <T> Page<T> of(List<T> rows, int limit, Function<T, String> cursor) {
		if (rows.size() <= limit) {
			return new Page<>(rows, null);
		}
		List<T> items = List.copyOf(rows.subList(0, limit));
		return new Page<>(items, cursor.apply(items.get(limit - 1)));
	}

	/** A {@code LIKE} pattern that matches the text literally anywhere; use with {@code ESCAPE '\'}. */
	public static String contains(String text) {
		return "%" + text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
	}
}
