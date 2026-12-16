package ledgerly.mockdata;

import java.time.LocalDate;
import java.time.ZoneId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

/**
 * The explicit command for {@link MockDataGenerator}: it exists only when
 * {@code ledgerly.mockdata.tenants} is given (see {@code backend/mock-data.ps1}), loads each named
 * tenant, prints what it wrote and ends the process. A normal start never creates this bean.
 */
@Component
@ConditionalOnProperty(name = "ledgerly.mockdata.tenants")
class MockDataRunner implements ApplicationRunner {
	private static final Logger log = LoggerFactory.getLogger(MockDataRunner.class);

	private final MockDataGenerator generator;
	private final ConfigurableApplicationContext context;
	private final String tenants;
	private final MockDataGenerator.Options options;

	MockDataRunner(MockDataGenerator generator, ConfigurableApplicationContext context,
			@Value("${ledgerly.mockdata.tenants}") String tenants, @Value("${ledgerly.mockdata.orders:20000}") int orders,
			@Value("${ledgerly.mockdata.customers:200}") int customers, @Value("${ledgerly.mockdata.items:500}") int items,
			@Value("${ledgerly.mockdata.months:18}") int months, @Value("${ledgerly.mockdata.seed:20260101}") long seed,
			@Value("${ledgerly.mockdata.as-of:}") String asOf) {
		this.generator = generator;
		this.context = context;
		this.tenants = tenants;
		this.options = new MockDataGenerator.Options(orders, customers, items, months, seed,
				asOf.isBlank() ? LocalDate.now(ZoneId.of("Asia/Seoul")) : LocalDate.parse(asOf));
	}

	@Override
	public void run(ApplicationArguments args) {
		int exit = 0;
		for (String tenant : tenants.split(",")) {
			try {
				MockDataGenerator.Result result = generator.generate(tenant.strip(), options);
				log.info("MOCK DATA {} {}: rows {}", result.tenant(), options, result.rows());
				log.info("MOCK DATA {}: orders {} invoices {}", result.tenant(), result.orderStatuses(), result.invoiceStatuses());
				log.info("MOCK DATA {}: simulate {} ms, load {} ms, verify {} ms, commit {} ms", result.tenant(), result.simulateMs(),
						result.loadMs(), result.verifyMs(), result.commitMs());
			} catch (Exception e) {
				log.error("MOCK DATA {} was not loaded: {}", tenant.strip(), e.getMessage(), e);
				exit = 1;
			}
		}
		int code = exit;
		System.exit(SpringApplication.exit(context, () -> code));
	}
}