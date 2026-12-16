package ledgerly.platform;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;

/**
 * Serves the built Vue application from the same server as the API, so that a deployment is one
 * service and the browser stays same-origin (which the session cookie and the absence of CORS
 * rely on).
 *
 * <p>The build puts the frontend's {@code dist} into {@code classpath:/static/}. Files that exist
 * are served as they are. Any other path that looks like a page of the application, such as
 * {@code /orders/123} or {@code /payments/toss/success}, answers with {@code index.html} and the
 * Vue router takes it from there. Paths that belong to the server ({@code /api}, {@code /webhooks},
 * {@code /health}, {@code /error}) and paths with a file extension never fall back: an unknown one
 * of those is a plain 404, not a page. Without a built frontend on the classpath (local
 * development with Vite, tests) nothing is served here at all.
 */
@Configuration
class WebAppConfiguration implements WebMvcConfigurer {
	private static final String STATIC = "classpath:/static/";

	@Override
	public void addResourceHandlers(ResourceHandlerRegistry registry) {
		// Vite puts a content hash in every file name under /assets, so they never change.
		registry.addResourceHandler("/assets/**")
				.addResourceLocations(STATIC + "assets/")
				.setCacheControl(CacheControl.maxAge(365, TimeUnit.DAYS).cachePublic().immutable());
		registry.addResourceHandler("/**")
				.addResourceLocations(STATIC)
				.setCacheControl(CacheControl.noCache())
				.resourceChain(true)
				.addResolver(new PageFallback());
	}

	static boolean isPage(String path) {
		String first = path.startsWith("/") ? path.substring(1) : path;
		int slash = first.indexOf('/');
		String head = slash < 0 ? first : first.substring(0, slash);
		if (head.equals("api") || head.equals("webhooks") || head.equals("health") || head.equals("error") || head.equals("assets")) {
			return false;
		}
		String last = first.substring(first.lastIndexOf('/') + 1);
		return !last.contains(".");
	}

	private static final class PageFallback extends PathResourceResolver {
		private final Resource index = new ClassPathResource("static/index.html");

		@Override
		protected Resource getResource(String resourcePath, Resource location) throws IOException {
			Resource found = resourcePath.isEmpty() ? null : super.getResource(resourcePath, location);
			if (found != null) {
				return found;
			}
			return isPage(resourcePath) && index.isReadable() ? index : null;
		}
	}
}