package ledgerly.platform;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The pieces every idempotent document endpoint needs: the header, the queue per key, the fingerprint. */
@Component
public class Idempotency {
	public static final String HEADER = "Idempotency-Key";

	private final JdbcTemplate jdbc;

	Idempotency(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * Makes requests with the same key run one after another until the transaction ends, so a
	 * waiting retry then finds the document the first attempt committed. {@code kind} keeps the
	 * keys of different document types apart.
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public void lock(String kind, UUID key) {
		UUID tenantId = TenantContext.required().tenantId();
		jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", (rs, i) -> 0, kind + ":" + tenantId + ":" + key);
	}

	public static UUID parse(String header) {
		try {
			return UUID.fromString(header == null ? "" : header.strip());
		} catch (IllegalArgumentException e) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED",
					"Send an " + HEADER + " header containing a UUID");
		}
	}

	/** Fingerprint of everything that defines a request, so a reused key with other content is caught. */
	public static String hash(Iterable<String> parts) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
					.digest(String.join("\n", parts).getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/** A stable key for one part of a request, e.g. the stock movement of one shipment line. */
	public static UUID derive(UUID key, UUID part) {
		return UUID.nameUUIDFromBytes((key + ":" + part).getBytes(StandardCharsets.UTF_8));
	}

	public static ApiException conflict() {
		return new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT",
				"This idempotency key was already used for a different request");
	}
}
