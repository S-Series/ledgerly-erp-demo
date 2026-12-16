package ledgerly.platform;

public record ApiError(String code, String message, String requestId) {
	public static ApiError of(String code, String message) {
		return new ApiError(code, message, RequestIdFilter.current());
	}
}
