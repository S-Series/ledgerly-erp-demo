package ledgerly.bank;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The signature on a bank notification: HMAC-SHA256 over the timestamp header, a dot and the raw
 * body, written as {@code sha256=<hex>}. The timestamp is part of what is signed, so an old
 * notification cannot be replayed with a fresh timestamp.
 */
public final class BankSignature {
	public static final String TIMESTAMP_HEADER = "X-Bank-Timestamp";
	public static final String SIGNATURE_HEADER = "X-Bank-Signature";
	private static final String PREFIX = "sha256=";

	private BankSignature() {}

	public static String sign(String secret, String timestamp, byte[] body) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
			return PREFIX + HexFormat.of().formatHex(mac.doFinal(body));
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Compares in constant time, so the answer's timing says nothing about how much of a guess was right. */
	public static boolean matches(String secret, String timestamp, byte[] body, String signature) {
		if (timestamp == null || signature == null) {
			return false;
		}
		return MessageDigest.isEqual(sign(secret, timestamp, body).getBytes(StandardCharsets.UTF_8),
				signature.strip().getBytes(StandardCharsets.UTF_8));
	}

	public static String sha256(byte[] body) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException(e);
		}
	}
}
