package ledgerly;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * One server serves the built frontend and the API. Here {@code src/test/resources/static} stands
 * in for the frontend build.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WebAppIntegrationTest {
	private static final String INDEX = "ledgerly-test-index";

	@Value("${local.server.port}") int port;
	private final HttpClient http = HttpClient.newHttpClient();

	private HttpResponse<String> send(String method, String path) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
				.method(method, HttpRequest.BodyPublishers.noBody()).build();
		return http.send(request, HttpResponse.BodyHandlers.ofString());
	}

	@Test
	void pagePathsAnswerWithTheApplicationWithoutASession() throws Exception {
		for (String path : new String[] { "/", "/login", "/orders/7c1f6c0e-0000-4000-8000-000000000001", "/reports",
				"/payments/toss/success?paymentKey=x&orderId=y&amount=1", "/payments/toss/fail?code=USER_CANCEL" }) {
			HttpResponse<String> reply = send("GET", path);
			assertThat(reply.statusCode()).as(path).isEqualTo(200);
			assertThat(reply.body()).as(path).contains(INDEX);
			assertThat(reply.headers().firstValue("Content-Type").orElse("")).as(path).startsWith("text/html");
			// A new deployment must be picked up on the next visit.
			assertThat(reply.headers().firstValue("Cache-Control").orElse("")).as(path).contains("no-cache");
		}
	}

	@Test
	void builtAssetsAreServedAndCachedForGood() throws Exception {
		HttpResponse<String> asset = send("GET", "/assets/app-test.js");
		assertThat(asset.statusCode()).isEqualTo(200);
		assertThat(asset.headers().firstValue("Cache-Control").orElse("")).contains("max-age=31536000").contains("immutable");
		// A file that does not exist is a 404, never the page: a stale script tag must fail loudly.
		assertThat(send("GET", "/assets/gone-1234.js").statusCode()).isEqualTo(404);
		assertThat(send("GET", "/no-such-file.ico").statusCode()).isEqualTo(404);
		assertThat(send("GET", "/static/index.html").statusCode()).isEqualTo(404);
	}

	@Test
	void theServersOwnPathsNeverTurnIntoThePage() throws Exception {
		HttpResponse<String> health = send("GET", "/health");
		assertThat(health.statusCode()).isEqualTo(200);
		assertThat(health.body()).contains("\"status\":\"ok\"");

		// The API still asks for a session, for paths that exist and paths that do not.
		for (String path : new String[] { "/api/orders", "/api/auth/me", "/api/no-such-thing", "/api" }) {
			HttpResponse<String> reply = send("GET", path);
			assertThat(reply.statusCode()).as(path).isEqualTo(401);
			assertThat(reply.body()).as(path).contains("UNAUTHENTICATED").doesNotContain(INDEX);
		}
		for (String path : new String[] { "/webhooks/no-such-bank", "/webhooks", "/health/extra", "/error/page" }) {
			HttpResponse<String> reply = send("GET", path);
			assertThat(reply.statusCode()).as(path).isIn(404, 405);
			assertThat(reply.body()).as(path).doesNotContain(INDEX);
		}
		// Nothing outside the API accepts a write without a session.
		assertThat(send("POST", "/orders").statusCode()).isEqualTo(401);
		assertThat(send("DELETE", "/").statusCode()).isEqualTo(401);
	}
}